package com.vaultflow.desk.sync

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import com.vaultflow.shared.sync.SasOutcome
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
    subtitle = "Keep your phone and this laptop in step, privately",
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
    val openPairWindow: () -> Unit = {},
    val closePairWindow: () -> Unit = {},
    val decideSas: (Boolean) -> Unit = {},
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
            openPairWindow = { scope.launch { service.openPairWindow() } },
            closePairWindow = { scope.launch { service.closePairWindow() } },
            decideSas = { match -> scope.launch { service.decideSas(match) } },
        )
    }
    SyncScreen(s, nowMs, actions)
}

/** "phone" for a peer that dials this Desk (no LAN hint), else "laptop" (Desk <-> Desk). */
internal fun peerKind(row: SyncPeerRow): String = if (row.peer.lanHint.isEmpty()) "phone" else "laptop"

/**
 * One readable status line (screens audit 2026-12-26): "Linked to phone · last sync 2 min ago", "Not linked yet",
 * "Sync is off". No node ids, ports or counters.
 */
internal fun syncHeadline(s: DeskSyncUiState, nowMs: Long): String {
    if (!s.settings.enabled) return "Sync is off"
    if (s.peers.isEmpty()) return "Not linked yet"
    val kinds = s.peers.map(::peerKind).distinct()
    val who = if (s.peers.size == 1) kinds.first() else "${s.peers.size} devices"
    val lastOk = s.peers.mapNotNull { it.state?.lastOkAtMs ?: it.peer.lastSeenMs.takeIf { ms -> ms > 0L } }.maxOrNull()
    return "Linked to $who · " + (lastOk?.let { "last sync " + com.vaultflow.shared.ui.HumanFormat.ago(it, nowMs) } ?: "not synced yet")
}

/** Stateless Sync screen (rendered by the UI selftest with synthetic state). */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SyncScreen(s: DeskSyncUiState, nowMs: Long, actions: SyncActions) {
    var address by remember(s.settings.bindAddress) { mutableStateOf(s.settings.bindAddress) }
    var portText by remember(s.settings.port) { mutableStateOf(s.settings.port.toString()) }
    var pairCode by remember { mutableStateOf("") }
    var otherWays by remember { mutableStateOf(false) }
    val picked = address.ifBlank { s.autoLan.orEmpty() }
    val c = Vf.colors
    val pairingShown = s.sas.open || s.sas.outcome != null || s.peers.isEmpty()
    LazyColumn(
        Modifier.readableWidth().fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(VfSpace.m),
        contentPadding = PaddingValues(bottom = VfSpace.huge),
    ) {
        // 1. Status: one plain sentence + the one primary action.
        item(key = "status") {
            VfCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(syncHeadline(s, nowMs), style = Vf.type.title, color = c.text)
                        val sub = when {
                            !s.settings.enabled -> "Turn it on to keep your phone and this laptop in step."
                            s.peers.isEmpty() -> "Pair your phone once. After that they stay in step on their own, on your Wi-Fi."
                            s.peers.any { it.state?.inFlight == true } -> "Syncing now…"
                            s.peers.any { it.state?.last?.ok == false } -> "The last sync did not finish. It tries again on its own."
                            else -> "Private: only your own devices can read it."
                        }
                        Text(sub, style = Vf.type.bodySmall, color = c.textMuted, modifier = Modifier.padding(top = VfSpace.xxs))
                    }
                    Spacer(Modifier.width(VfSpace.m))
                    when {
                        !s.settings.enabled -> VfButton(
                            "Turn sync on",
                            { actions.applySettings(s.settings.copy(enabled = true, bindAddress = address)) },
                            kind = ButtonKind.PRIMARY,
                        )
                        s.peers.isEmpty() -> Unit // the pairing card below carries the primary action
                        else -> VfButton(
                            "Sync now",
                            actions.syncNow,
                            kind = ButtonKind.PRIMARY,
                            icon = VfIcons.Refresh,
                            enabled = s.peers.any { it.peer.lanHint.isNotEmpty() || it.peer.tailnetHint != null } && s.peers.none { it.state?.inFlight == true },
                        )
                    }
                }
                s.message?.let { Banner(it, tone = Tone.INFO, modifier = Modifier.padding(top = VfSpace.s)) }
            }
        }
        // 2. Pairing: the 6 digits, big.
        if (s.settings.enabled && pairingShown) item(key = "pair") {
            VfCard {
                Text(if (s.peers.isEmpty()) "Pair your phone" else "Pair another device", style = Vf.type.title, color = c.text)
                Column(Modifier.padding(top = VfSpace.s), verticalArrangement = Arrangement.spacedBy(VfSpace.s)) {
                    SasPairSection(s, nowMs, actions)
                    Row { VfButton(if (otherWays) "Hide other ways to pair" else "Other ways to pair", { otherWays = !otherWays }, kind = ButtonKind.GHOST, compact = true) }
                    if (otherWays) OtherWaysToPair(s, nowMs, actions, pairCode) { pairCode = it }
                }
            }
        }
        // 3. Paired devices: plain rows; ids and counters behind Details.
        if (s.peers.isNotEmpty()) {
            item(key = "peers-h") {
                SectionHeader("Linked devices", count = s.peers.size) {
                    if (!pairingShown && s.settings.enabled) VfButton("Pair another device", actions.openPairWindow, kind = ButtonKind.GHOST, icon = VfIcons.Plus, compact = true, enabled = s.listening != null)
                }
            }
        }
        items(s.peers, key = { it.peer.node }) { row ->
            VfCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(peerKind(row).replaceFirstChar { it.uppercase() }, style = Vf.type.bodyStrong, color = c.text)
                        val st = row.state
                        val line = when {
                            st?.inFlight == true -> "Syncing now…"
                            st?.last?.ok == false -> "Last sync did not finish" + (st.retryAtMs?.let { " · tries again at ${time(it)}" } ?: "")
                            st?.lastOkAtMs != null -> "Last sync " + com.vaultflow.shared.ui.HumanFormat.ago(st.lastOkAtMs!!, nowMs)
                            row.peer.lastSeenMs > 0L -> "Last seen " + com.vaultflow.shared.ui.HumanFormat.ago(row.peer.lastSeenMs, nowMs)
                            else -> "Not synced yet"
                        }
                        Text(line, style = Vf.type.caption, color = c.textMuted)
                        if (row.peer.tailnetHint != null) Text("Also syncs when you are away (Tailscale)", style = Vf.type.caption, color = c.textFaint)
                    }
                    VfButton("Unpair", { actions.unpair(row.peer.node) }, kind = ButtonKind.GHOST, compact = true)
                }
                com.vaultflow.shared.ui.kit.DetailsDisclosure {
                    val st = row.state
                    val last = st?.last
                    SelectionContainer {
                        Text(
                            buildString {
                                append("Device id ${row.peer.node} · paired ${time(row.peer.pairedAtMs)} · last ack seq ${row.peer.lastAckSeq}")
                                row.peer.lanHint.takeIf { it.isNotEmpty() }?.let { append(" · LAN $it") }
                                row.peer.tailnetHint?.let { append(" · Tailscale $it") }
                                if (last != null) append("\nLast session ${time(last.startedAtMs)} (${last.reason}) · sent ${last.sent} · received ${last.received} · held ${last.heldByUs}/${last.heldByPeer}")
                                if (st != null && st.failures > 0) append(" · ${st.failures} failure(s), retry ${time(st.retryAtMs)}")
                                last?.error?.let { append(" · $it") }
                            },
                            style = Vf.type.mono.copy(fontSize = Vf.type.caption.fontSize),
                            color = c.textFaint,
                        )
                    }
                }
            }
        }
        // 4. Waiting changes / conflicts: only when there are any.
        if (s.held.isNotEmpty()) {
            item(key = "held-h") { SectionHeader("Needs a look", count = s.held.size) }
            items(s.held, key = { "${it.kind}:${it.scope}" }) { h ->
                VfCard {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(heldTitle(h.kind), style = Vf.type.bodyStrong, color = c.text)
                            Text("Since ${time(h.createdAtMs)}", style = Vf.type.caption, color = c.textFaint)
                        }
                        if (h.kind != "sync_conflict") VfButton("Retry", { actions.retryHeld(h) }, kind = ButtonKind.SECONDARY, compact = true)
                        VfButton("Dismiss", { actions.dismissHeld(h) }, kind = ButtonKind.GHOST, compact = true)
                    }
                    com.vaultflow.shared.ui.kit.DetailsDisclosure {
                        Text("${h.kind} · ${h.scope} · ${h.messageCode}", style = Vf.type.mono.copy(fontSize = Vf.type.caption.fontSize), color = c.textFaint)
                    }
                }
            }
        }
        // 5. Connection settings: collapsed; network names, port and Tailscale live here.
        item(key = "listener") {
            VfCard {
                com.vaultflow.shared.ui.kit.DetailsDisclosure(label = "Connection settings", hideLabel = "Hide connection settings", initiallyOpen = s.settings.enabled && s.interfaces.isEmpty() && !s.loopbackMode) {
                    Column(verticalArrangement = Arrangement.spacedBy(VfSpace.s)) {
                        Text(
                            when {
                                s.listening != null -> "Ready for your phone on this network."
                                s.settings.enabled -> "Starting…"
                                else -> "Off."
                            },
                            style = Vf.type.bodySmall,
                            color = c.textMuted,
                        )
                        if (s.loopbackMode) {
                            Text("Test mode: this laptop only.", style = Vf.type.bodySmall, color = c.textMuted)
                        } else if (s.interfaces.isEmpty()) {
                            Text("No home network found. Connect to your Wi-Fi or a cable.", style = Vf.type.bodySmall, color = c.warning)
                        } else {
                            Text("Network to use:", style = Vf.type.label, color = c.textMuted)
                            // Real Wi-Fi / Ethernet first (LanInterfaces.order); chips wrap instead of clipping.
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(VfSpace.s), verticalArrangement = Arrangement.spacedBy(VfSpace.xs)) {
                                for (ni in s.interfaces) {
                                    VfChip(
                                        "${ni.displayName}  ${ni.address}",
                                        selected = picked == ni.address,
                                        // Choice chip: picked = accent-soft, others = neutral outline (not two accent pills).
                                        outlined = picked != ni.address,
                                        onClick = { address = ni.address },
                                    )
                                }
                            }
                            if (address.isBlank() && s.autoLan != null) Text("Picked automatically", style = Vf.type.caption, color = c.textFaint)
                        }
                        Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(VfSpace.s)) {
                            VfTextField(portText, { portText = it.filter(Char::isDigit).take(5) }, placeholder = "Port", label = "Port", modifier = Modifier.width(VfSpace.huge * 3))
                            val port = portText.toIntOrNull()?.takeIf { it in 1..65535 }
                            VfButton(
                                if (s.settings.enabled) "Apply" else "Turn sync on",
                                { actions.applySettings(DeskSyncSettings(enabled = true, bindAddress = address, port = port ?: DeskSyncSettings.DEFAULT_PORT, tailscale = s.settings.tailscale)) },
                                kind = ButtonKind.SECONDARY,
                                enabled = port != null,
                            )
                            if (s.settings.enabled) {
                                VfButton("Turn sync off", { actions.applySettings(s.settings.copy(enabled = false)) }, kind = ButtonKind.GHOST)
                            }
                        }
                        TailnetRow(s, actions)
                        // Read-only hint (the app never runs netsh / admin commands): docs/sync-tailscale.md.
                        if (s.tailnetDetected) SelectionContainer { Text(TAILNET_FIREWALL_HINT, style = Vf.type.caption, color = c.textFaint) }
                        Text("Windows may ask once to allow Saathi on private networks: allow it for Private only.", style = Vf.type.caption, color = c.textFaint)
                        SelectionContainer {
                            Text(
                                "This device ${s.nodeId} · ${s.listenerStatus}" + (s.listening?.let { " · $it" } ?: ""),
                                style = Vf.type.mono.copy(fontSize = Vf.type.caption.fontSize),
                                color = c.textFaint,
                            )
                        }
                        s.lastServed?.let { r ->
                            Text("Last session served: sent ${r.sent} · received ${r.received} · held ${r.heldByUs}", style = Vf.type.caption, color = c.textFaint)
                        }
                    }
                }
            }
        }
    }
}

/** Plain title for a held sync note (ids behind Details). */
internal fun heldTitle(kind: String): String = when (kind) {
    "sync_conflict" -> "The same thing was changed on both devices. The newest change was kept."
    "sync_gap", "sync_fork" -> "Some changes arrived out of order. Retry fetches them again."
    "sync_rejected", "sync_event_rejected", "sync_event_too_large" -> "Some changes from the other device could not be saved."
    "sync_disabled" -> "Sync is off on the other device."
    else -> "Some changes are waiting to sync."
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

/** The 6-digit flow: open the window, compare the digits, Match / Don't match (owner decision 2026-12-26). */
@Composable
private fun SasPairSection(s: DeskSyncUiState, nowMs: Long, actions: SyncActions) {
    val c = Vf.colors
    val w = s.sas
    if (!w.open) {
        when (w.outcome) {
            SasOutcome.PAIRED -> Banner("Paired. The phone syncs now.", tone = Tone.SUCCESS)
            SasOutcome.MISMATCH_HERE, SasOutcome.MISMATCH_PEER -> Banner(
                "The numbers did not match, so nothing was paired. If the two screens showed different numbers, another device may be on this network.",
                tone = Tone.WARNING,
                title = "Pairing stopped",
            )
            SasOutcome.LOCKED_OUT -> Banner("Too many pairing attempts, so pairing closed. Open it again when you are ready.", tone = Tone.WARNING)
            SasOutcome.EXPIRED -> Banner("Pairing closed after 5 minutes.", tone = Tone.INFO)
            else -> Unit
        }
        Text("On the phone: More → Settings → Sync → Pair. Both screens then show the same 6 digits.", style = Vf.type.bodySmall, color = c.textMuted)
        Row { VfButton("Pair a phone", actions.openPairWindow, icon = VfIcons.Link, kind = ButtonKind.PRIMARY, enabled = s.listening != null) }
        return
    }
    val digits = w.digits
    if (digits == null) {
        val left = ((w.expiresAtMs - nowMs) / 1000).coerceAtLeast(0)
        Text("Waiting for the phone. On the phone tap Pair with laptop. If it does not find this laptop, type ${s.listening ?: "-"}", style = Vf.type.bodySmall, color = c.text)
        Text("Open for ${left / 60}:${(left % 60).toString().padStart(2, '0')} · try ${w.attemptsUsed} of 3", style = Vf.type.caption, color = c.textFaint)
        if (w.outcome != null) Text("The last attempt did not finish. Try again on the phone.", style = Vf.type.caption, color = c.warning)
        Row { VfButton("Cancel", actions.closePairWindow, kind = ButtonKind.GHOST, compact = true) }
        return
    }
    Text(digits, style = Vf.type.display.copy(fontSize = androidx.compose.ui.unit.TextUnit(56f, androidx.compose.ui.unit.TextUnitType.Sp), letterSpacing = androidx.compose.ui.unit.TextUnit(4f, androidx.compose.ui.unit.TextUnitType.Sp)), color = c.text)
    Text("Do the numbers match the phone?", style = Vf.type.title, color = c.text)
    if (w.awaitingDecision) {
        Row(horizontalArrangement = Arrangement.spacedBy(VfSpace.s)) {
            VfButton("Match", { actions.decideSas(true) }, kind = ButtonKind.PRIMARY)
            VfButton("Don't match", { actions.decideSas(false) }, kind = ButtonKind.GHOST)
        }
    } else {
        Text("Waiting for the phone…", style = Vf.type.caption, color = c.textFaint)
    }
}

/** Fallback (Desk <-> Desk and older phones): the one-time QR / text code, and pasting another Desk's code. */
@Composable
private fun OtherWaysToPair(s: DeskSyncUiState, nowMs: Long, actions: SyncActions, pairCode: String, setPairCode: (String) -> Unit) {
    val c = Vf.colors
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
        setPairCode,
        placeholder = "Paste the code shown on the other Desk",
        label = "Pair with code",
        modifier = Modifier.fillMaxWidth(),
    ) {
        VfButton("Pair", {
            val code = pairCode
            setPairCode("")
            actions.pairWithCode(code)
        }, kind = ButtonKind.PRIMARY, enabled = pairCode.isNotBlank() && s.settings.enabled, compact = true)
    }
}
