package com.vaultflow.desk.sync

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.vaultflow.shared.sync.HeldSyncEntry
import com.vaultflow.shared.ui.ExtraDestination
import com.vaultflow.shared.ui.IstFormatter
import com.vaultflow.shared.ui.kit.Banner
import com.vaultflow.shared.ui.kit.ButtonKind
import com.vaultflow.shared.ui.kit.NavItem
import com.vaultflow.shared.ui.kit.SectionHeader
import com.vaultflow.shared.ui.kit.Tone
import com.vaultflow.shared.ui.kit.VfButton
import com.vaultflow.shared.ui.kit.VfCard
import com.vaultflow.shared.ui.kit.VfChip
import com.vaultflow.shared.ui.kit.VfDivider
import com.vaultflow.shared.ui.kit.VfTextField
import com.vaultflow.shared.ui.kit.readableWidth
import com.vaultflow.shared.ui.theme.Vf
import com.vaultflow.shared.ui.theme.VfIcons
import com.vaultflow.shared.ui.theme.VfSpace
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private fun time(ms: Long?): String = if (ms == null || ms <= 0L) "-" else IstFormatter.formatTime(ms)

internal const val DESK_SYNC_ID = "desk-sync"

/** Sidebar destination for the Sync screen; [onOpen] refreshes the service when the screen is shown. */
internal fun syncDestination(content: @Composable () -> Unit) = ExtraDestination(
    nav = NavItem(DESK_SYNC_ID, "Sync", VfIcons.Link, group = "Desk"),
    title = "Sync",
    subtitle = "Phone and laptop over your Wi-Fi (LAN) or Tailscale · end-to-end encrypted",
    content = content,
)

/**
 * Desk Sync tab (Slice 7b): listener (interface + port + on/off), pairing QR + copyable code,
 * "Pair with code", paired peers (last seen / last ack seq / last session), held & conflict notes,
 * Sync now, Unpair. Counts and ids only; never event content.
 */
/** Callbacks for [SyncScreen]; defaults are no-ops (screenshots). */
internal class SyncActions(
    val applySettings: (DeskSyncSettings) -> Unit = {},
    val createOffer: () -> Unit = {},
    val cancelOffer: () -> Unit = {},
    val pairWithCode: (String) -> Unit = {},
    val syncNow: () -> Unit = {},
    val unpair: (String) -> Unit = {},
    val retryHeld: (HeldSyncEntry) -> Unit = {},
    val dismissHeld: (HeldSyncEntry) -> Unit = {},
    val copy: (String) -> Unit = {},
)

@Composable
internal fun SyncPanel(service: DeskSyncService, scope: CoroutineScope) {
    val s by service.state.collectAsState()
    var nowMs by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        service.refresh()
        while (true) {
            nowMs = System.currentTimeMillis()
            delay(1_000)
        }
    }
    val actions = remember(service, scope) {
        SyncActions(
            applySettings = { scope.launch { service.applySettings(it) } },
            createOffer = { scope.launch { service.createPairingOffer() } },
            cancelOffer = { scope.launch { service.cancelPairingOffer() } },
            pairWithCode = { code -> scope.launch { service.pairWithCode(code) } },
            syncNow = { scope.launch { service.syncNow("manual") } },
            unpair = { node -> scope.launch { service.unpair(node) } },
            retryHeld = { h -> scope.launch { service.retryHeld(h) } },
            dismissHeld = { h -> scope.launch { service.dismissHeld(h) } },
            copy = { Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(it), null) },
        )
    }
    SyncScreen(s, nowMs, actions)
}

/** Stateless Sync screen (rendered by the UI selftest with synthetic state). */
@Composable
internal fun SyncScreen(s: DeskSyncUiState, nowMs: Long, actions: SyncActions) {
    var address by remember(s.settings.bindAddress) { mutableStateOf(s.settings.bindAddress) }
    var portText by remember(s.settings.port) { mutableStateOf(s.settings.port.toString()) }
    var pairCode by remember { mutableStateOf("") }
    val c = Vf.colors
    LazyColumn(
        Modifier.readableWidth().fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(VfSpace.m),
        contentPadding = PaddingValues(bottom = VfSpace.huge),
    ) {
        item(key = "status") {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(VfSpace.s)) {
                VfChip(
                    if (s.listening != null) "Listening" else if (s.settings.enabled) "Starting" else "Off",
                    tone = if (s.listening != null) Tone.SUCCESS else Tone.NEUTRAL,
                    icon = VfIcons.Dot,
                )
                Text("This device ${s.nodeId}", style = Vf.type.caption, color = c.textFaint)
                Spacer(Modifier.weight(1f))
                Text(s.listenerStatus, style = Vf.type.caption, color = c.textFaint)
            }
            s.message?.let { Banner(it, tone = Tone.INFO, modifier = Modifier.padding(top = VfSpace.s)) }
        }
        item(key = "listener") {
            VfCard {
                Text("Listener", style = Vf.type.title, color = c.text)
                Column(Modifier.padding(top = VfSpace.s), verticalArrangement = Arrangement.spacedBy(VfSpace.s)) {
                    if (s.loopbackMode) {
                        Text("Loopback selftest mode: 127.0.0.1 only", style = Vf.type.bodySmall, color = c.textMuted)
                    } else if (s.interfaces.isEmpty()) {
                        Text("No up, site-local IPv4 interface found (connect to your home Wi-Fi / LAN).", style = Vf.type.bodySmall, color = c.warning)
                    } else {
                        Text("Bind to one interface only, never all:", style = Vf.type.label, color = c.textMuted)
                        Row(horizontalArrangement = Arrangement.spacedBy(VfSpace.s)) {
                            for (ni in s.interfaces) {
                                VfChip(
                                    "${ni.address}  ${ni.displayName}",
                                    selected = address == ni.address,
                                    // Choice chip: picked = accent-soft, others = neutral outline (not two accent pills).
                                    outlined = address != ni.address,
                                    onClick = { address = ni.address },
                                )
                            }
                        }
                    }
                    Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(VfSpace.s)) {
                        VfTextField(portText, { portText = it.filter(Char::isDigit).take(5) }, placeholder = "Port", label = "Port", modifier = Modifier.width(VfSpace.huge * 3))
                        val port = portText.toIntOrNull()?.takeIf { it in 1..65535 }
                        VfButton(
                            if (s.settings.enabled) "Apply" else "Turn sync on",
                            { actions.applySettings(DeskSyncSettings(enabled = true, bindAddress = address, port = port ?: DeskSyncSettings.DEFAULT_PORT)) },
                            kind = ButtonKind.PRIMARY,
                            enabled = port != null,
                        )
                        if (s.settings.enabled) {
                            VfButton("Turn off", { actions.applySettings(s.settings.copy(enabled = false)) }, kind = ButtonKind.GHOST)
                        }
                    }
                    TailnetRow(s, actions)
                    // Read-only hint (the app never runs netsh / admin commands): docs/sync-tailscale.md.
                    if (s.tailnetDetected) SelectionContainer { Text(TAILNET_FIREWALL_HINT, style = Vf.type.caption, color = c.textFaint) }
                    Text("Windows may ask once to allow Java on private networks: allow it for Private only.", style = Vf.type.caption, color = c.textFaint)
                }
            }
        }
        item(key = "pair") {
            VfCard {
                Text("Pair a device", style = Vf.type.title, color = c.text)
                Column(Modifier.padding(top = VfSpace.s), verticalArrangement = Arrangement.spacedBy(VfSpace.s)) {
                    val offer = s.offer?.takeIf { nowMs < it.expiresAtMs }
                    if (offer == null) {
                        Row { VfButton("Show pairing code", actions.createOffer, icon = VfIcons.Link, enabled = s.listening != null) }
                    } else {
                        Text(
                            "Scan with the phone, or paste the code into the other Desk. One use, expires in ${(offer.expiresAtMs - nowMs) / 1000}s.",
                            style = Vf.type.bodySmall,
                            color = c.textMuted,
                        )
                        PairingQrImage(offer.code)
                        SelectionContainer { Text(offer.code, style = Vf.type.mono, color = c.text) }
                        Row(horizontalArrangement = Arrangement.spacedBy(VfSpace.s)) {
                            VfButton("Copy code", { actions.copy(offer.code) }, compact = true)
                            VfButton("Cancel", actions.cancelOffer, kind = ButtonKind.GHOST, compact = true)
                        }
                    }
                    VfDivider(Modifier.padding(vertical = VfSpace.xs))
                    VfTextField(
                        pairCode,
                        { pairCode = it },
                        placeholder = "Paste the code shown on the other Desk",
                        label = "Pair with code",
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        VfButton("Pair", {
                            val code = pairCode
                            pairCode = ""
                            actions.pairWithCode(code)
                        }, kind = ButtonKind.PRIMARY, enabled = pairCode.isNotBlank() && s.settings.enabled, compact = true)
                    }
                }
            }
        }
        item(key = "peers-h") { SectionHeader("Paired devices", count = s.peers.size) }
        if (s.peers.isEmpty()) {
            item(key = "peers-empty") { Text("No paired devices yet.", style = Vf.type.bodySmall, color = c.textMuted) }
        }
        items(s.peers, key = { it.peer.node }) { row ->
            VfCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(row.peer.lanHint.ifEmpty { "Phone (dials this Desk)" }, style = Vf.type.bodyStrong, color = c.text)
                        row.peer.tailnetHint?.let { Text("Tailscale $it", style = Vf.type.caption, color = c.textMuted) }
                        Text(
                            "${row.peer.node} · last seen ${time(row.peer.lastSeenMs)} · last ack seq ${row.peer.lastAckSeq} · paired ${time(row.peer.pairedAtMs)}",
                            style = Vf.type.caption,
                            color = c.textFaint,
                        )
                    }
                    val st = row.state
                    if (st?.inFlight == true) VfChip("Syncing…", tone = Tone.ACCENT)
                    else st?.last?.let { VfChip(if (it.ok) "Last sync ok" else "Last sync failed", tone = if (it.ok) Tone.SUCCESS else Tone.DANGER) }
                    Spacer(Modifier.width(VfSpace.s))
                    VfButton("Sync now", actions.syncNow, icon = VfIcons.Refresh, enabled = (row.peer.lanHint.isNotEmpty() || row.peer.tailnetHint != null) && s.settings.enabled, compact = true)
                    VfButton("Unpair", { actions.unpair(row.peer.node) }, kind = ButtonKind.GHOST, compact = true)
                }
                row.state?.let { st ->
                    val last = st.last
                    val detail = buildString {
                        if (last != null) append("Last session ${time(last.startedAtMs)} (${last.reason}) · sent ${last.sent} · received ${last.received} · held ${last.heldByUs}/${last.heldByPeer}")
                        if (st.failures > 0) append(" · ${st.failures} failure(s), retry ${time(st.retryAtMs)}")
                        last?.error?.let { append(" · $it") }
                    }
                    if (detail.isNotEmpty()) Text(detail, style = Vf.type.caption, color = c.textMuted, modifier = Modifier.padding(top = VfSpace.xs))
                }
            }
        }
        item(key = "held-h") {
            s.lastServed?.let { r ->
                Text("Last session served: ${r.peer} · sent ${r.sent} · received ${r.received} · held ${r.heldByUs}", style = Vf.type.caption, color = c.textFaint)
            }
            SectionHeader("Held, quarantined and conflict notes", count = s.held.size)
        }
        items(s.held, key = { "${it.kind}:${it.scope}" }) { h ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                VfChip(h.kind.replace('_', ' '), tone = if (h.kind == "sync_conflict") Tone.WARNING else Tone.NEUTRAL)
                Spacer(Modifier.width(VfSpace.s))
                Text("${h.scope} · ${h.messageCode} · ${time(h.createdAtMs)}", style = Vf.type.bodySmall, color = c.text, modifier = Modifier.weight(1f))
                if (h.kind != "sync_conflict") VfButton("Retry", { actions.retryHeld(h) }, kind = ButtonKind.GHOST, compact = true)
                VfButton("Dismiss", { actions.dismissHeld(h) }, kind = ButtonKind.GHOST, compact = true)
            }
        }
    }
}

/** One line under the Tailscale row whenever a Tailscale interface is up (robustness audit 2026-12-26). */
internal const val TAILNET_FIREWALL_HINT =
    "If the phone can't reach this laptop over Tailscale: in admin PowerShell run " +
        "Get-NetConnectionProfile -InterfaceAlias Tailscale (should be Private) and scripts/sync-firewall.ps1 -Apply"

/**
 * "Reachable over Tailscale: 100.x.y.z" while the Tailscale listener is bound (owner decision 2026-12-26),
 * with an on/off switch. Tailscale itself is installed and signed in by the owner (docs/sync-tailscale.md).
 */
@Composable
private fun TailnetRow(s: DeskSyncUiState, actions: SyncActions) {
    val c = Vf.colors
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(VfSpace.s)) {
        val text = when {
            s.tailnet != null -> "Reachable over Tailscale: ${s.tailnet.substringBeforeLast(':').removePrefix("[").removeSuffix("]")}"
            !s.settings.tailscale -> "Tailscale: off"
            s.settings.enabled -> "Tailscale: not detected (install it and sign in to sync when apart)"
            else -> "Tailscale: used when sync is on and Tailscale is running"
        }
        Text(text, style = Vf.type.bodySmall, color = if (s.tailnet != null) c.text else c.textMuted, modifier = Modifier.weight(1f))
        VfButton(
            if (s.settings.tailscale) "Tailscale off" else "Tailscale on",
            { actions.applySettings(s.settings.copy(tailscale = !s.settings.tailscale)) },
            kind = ButtonKind.GHOST,
            compact = true,
        )
    }
}
