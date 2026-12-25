package com.vaultflow.desk.sync

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.vaultflow.shared.ui.IstFormatter
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private fun time(ms: Long?): String = if (ms == null || ms <= 0L) "-" else IstFormatter.formatTime(ms)

/**
 * Desk Sync tab (Slice 7b): listener (interface + port + on/off), pairing QR + copyable code,
 * "Pair with code", paired peers (last seen / last ack seq / last session), held & conflict notes,
 * Sync now, Unpair. Counts and ids only; never event content.
 */
@Composable
internal fun SyncPanel(service: DeskSyncService, scope: CoroutineScope) {
    val s by service.state.collectAsState()
    var address by remember(s.settings.bindAddress) { mutableStateOf(s.settings.bindAddress) }
    var portText by remember(s.settings.port) { mutableStateOf(s.settings.port.toString()) }
    var pairCode by remember { mutableStateOf("") }
    var nowMs by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            nowMs = System.currentTimeMillis()
            delay(1_000)
        }
    }
    LazyColumn(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            Text("Sync (LAN only)", style = MaterialTheme.typography.titleLarge)
            Text("This device: ${s.nodeId} · listener: ${s.listenerStatus}", style = MaterialTheme.typography.bodySmall)
            s.message?.let { Text(it, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold) }
        }
        item {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Listener", fontWeight = FontWeight.Bold)
                    if (s.loopbackMode) {
                        Text("Loopback selftest mode: 127.0.0.1 only", style = MaterialTheme.typography.bodySmall)
                    } else if (s.interfaces.isEmpty()) {
                        Text("No up, site-local IPv4 interface found (connect to your home Wi-Fi / LAN).", style = MaterialTheme.typography.bodySmall)
                    } else {
                        Text("Bind to (one interface only, never all):", style = MaterialTheme.typography.bodySmall)
                        for (ni in s.interfaces) {
                            TextButton(onClick = { address = ni.address }) {
                                Text("${if (address == ni.address) "(*)" else "( )"} ${ni.address}  ${ni.displayName}")
                            }
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(portText, { portText = it.filter(Char::isDigit).take(5) }, label = { Text("Port") }, singleLine = true)
                        val port = portText.toIntOrNull()?.takeIf { it in 1..65535 }
                        Button(
                            enabled = port != null,
                            onClick = { scope.launch { service.applySettings(DeskSyncSettings(enabled = true, bindAddress = address, port = port ?: DeskSyncSettings.DEFAULT_PORT)) } },
                        ) { Text(if (s.settings.enabled) "Apply" else "Turn sync on") }
                        if (s.settings.enabled) {
                            TextButton(onClick = { scope.launch { service.applySettings(s.settings.copy(enabled = false)) } }) { Text("Turn off") }
                        }
                    }
                    Text("Windows may ask once to allow Java on private networks: allow it for Private only.", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        item {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Pair a device", fontWeight = FontWeight.Bold)
                    val offer = s.offer?.takeIf { nowMs < it.expiresAtMs }
                    if (offer == null) {
                        Button(enabled = s.listening != null, onClick = { scope.launch { service.createPairingOffer() } }) { Text("Show pairing code") }
                    } else {
                        Text("Scan with the phone, or paste the code into the other Desk. One use, expires in ${(offer.expiresAtMs - nowMs) / 1000}s.", style = MaterialTheme.typography.bodySmall)
                        PairingQrImage(offer.code)
                        SelectionContainer { Text(offer.code, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall) }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextButton(onClick = { Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(offer.code), null) }) { Text("Copy code") }
                            TextButton(onClick = { scope.launch { service.cancelPairingOffer() } }) { Text("Cancel") }
                        }
                    }
                    OutlinedTextField(pairCode, { pairCode = it }, label = { Text("Pair with code (from the other Desk)") }, modifier = Modifier.fillMaxWidth())
                    Button(enabled = pairCode.isNotBlank() && s.settings.enabled, onClick = {
                        val code = pairCode
                        pairCode = ""
                        scope.launch { service.pairWithCode(code) }
                    }) { Text("Pair") }
                }
            }
        }
        item { Text("Paired peers (${s.peers.size})", fontWeight = FontWeight.Bold) }
        items(s.peers, key = { it.peer.node }) { row ->
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    Text("${row.peer.node} · ${row.peer.lanHint.ifEmpty { "dials us (phone)" }}")
                    Text(
                        "last seen ${time(row.peer.lastSeenMs)} · last ack seq ${row.peer.lastAckSeq} · paired ${time(row.peer.pairedAtMs)}",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    row.state?.let { st ->
                        val last = st.last
                        Text(
                            buildString {
                                append(if (st.inFlight) "syncing… " else "")
                                if (last != null) append("last session ${time(last.startedAtMs)} (${last.reason}): ${if (last.ok) "ok" else "failed"} · sent ${last.sent} · received ${last.received} · held ${last.heldByUs}/${last.heldByPeer}")
                                if (st.failures > 0) append(" · ${st.failures} failure(s), retry ${time(st.retryAtMs)}")
                                last?.error?.let { append(" · $it") }
                            },
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(enabled = row.peer.lanHint.isNotEmpty() && s.settings.enabled, onClick = { scope.launch { service.syncNow("manual") } }) { Text("Sync now") }
                        TextButton(onClick = { scope.launch { service.unpair(row.peer.node) } }) { Text("Unpair") }
                    }
                }
            }
        }
        item {
            s.lastServed?.let { r ->
                Text("Last session served: ${r.peer} · sent ${r.sent} · received ${r.received} · held ${r.heldByUs}", style = MaterialTheme.typography.bodySmall)
            }
            Text("Held / quarantined / conflict notes (${s.held.size})", fontWeight = FontWeight.Bold)
        }
        items(s.held, key = { "${it.kind}:${it.scope}" }) { h ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("[${h.kind}] ${h.scope} · ${h.messageCode} · ${time(h.createdAtMs)}", modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                if (h.kind != "sync_conflict") TextButton(onClick = { scope.launch { service.retryHeld(h) } }) { Text("Retry") }
                TextButton(onClick = { scope.launch { service.dismissHeld(h) } }) { Text("Dismiss") }
            }
        }
    }
}
