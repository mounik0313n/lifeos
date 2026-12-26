package com.vaultflow.desk.security

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.vaultflow.shared.security.AppLock
import com.vaultflow.shared.security.LockState
import kotlinx.coroutines.launch

/** The only thing composed while locked: no vault content, no titles. */
@Composable
internal fun LockScreen(lock: AppLock) {
    val state by lock.state.collectAsState()
    val message by lock.message.collectAsState()
    val scope = rememberCoroutineScope()
    MaterialTheme {
        Surface(Modifier.fillMaxSize()) {
            Column(
                Modifier.fillMaxSize().padding(32.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text("${com.vaultflow.shared.AppBrand.NAME} is locked", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(8.dp))
                Text("Unlock with your Windows password.", style = MaterialTheme.typography.bodyMedium)
                Text(
                    "PIN / Windows Hello is not supported yet. Can't unlock? Restart with --no-lock and turn App lock off in Security.",
                    style = MaterialTheme.typography.bodySmall,
                )
                Spacer(Modifier.height(16.dp))
                Button(
                    enabled = state != LockState.Unlocking,
                    onClick = { scope.launch { lock.unlock() } },
                ) { Text(if (state == LockState.Unlocking) "Waiting for Windows Security…" else "Unlock") }
                message?.let {
                    Spacer(Modifier.height(8.dp))
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
}

/** More → Security (kit styling, screens audit 2026-12-26): app lock on/off, Lock now; key facts behind Details. */
@Composable
internal fun SecurityPanel(security: DeskSecurity) {
    val s by security.status.collectAsState()
    val c = com.vaultflow.shared.ui.theme.Vf.colors
    val t = com.vaultflow.shared.ui.theme.Vf.type
    val sp = com.vaultflow.shared.ui.theme.VfSpace
    Column(Modifier.then(Modifier).padding(bottom = sp.huge), verticalArrangement = Arrangement.spacedBy(sp.s)) {
        com.vaultflow.shared.ui.kit.VfCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("App lock", style = t.bodyStrong, color = c.text)
                    Text("Asks for your Windows password when Saathi starts and after ${security.lock.idleTimeoutMs / 60_000} min idle.", style = t.bodySmall, color = c.textMuted)
                }
                com.vaultflow.shared.ui.kit.Segmented(listOf(false to "Off", true to "On"), s.requireUnlock, { security.setRequireUnlock(it) }, description = "App lock")
            }
            Text(
                "Off by default. PIN and Windows Hello are not supported yet, so turn this on only if you sign in to Windows with a password. " +
                    "Health items ask again after ${security.lock.sensitiveReauthMs / 60_000} min.",
                style = t.caption,
                color = c.textFaint,
                modifier = Modifier.padding(top = sp.s),
            )
            if (s.noLockFlag) Text("Locking is off for this run (started with --no-lock).", style = t.caption, color = c.danger)
            if (s.requireUnlock && !s.noLockFlag) Row(Modifier.padding(top = sp.s)) {
                com.vaultflow.shared.ui.kit.VfButton("Lock now", { security.lock.lockNow() }, kind = com.vaultflow.shared.ui.kit.ButtonKind.SECONDARY, icon = com.vaultflow.shared.ui.theme.VfIcons.Lock, compact = true)
            }
        }
        com.vaultflow.shared.ui.kit.VfCard {
            Text("Your data is encrypted", style = t.bodyStrong, color = c.text)
            Text("Everything Saathi stores on this laptop is encrypted, whether the app lock is on or off.", style = t.bodySmall, color = c.textMuted)
            com.vaultflow.shared.ui.kit.DetailsDisclosure {
                Text("Database key: ${s.keyMode} · protection: ${s.keyProtection}", style = t.caption, color = c.textFaint)
                Text(
                    "Last migration: ${s.migration}" + (s.migrationMs?.let { " ($it ms)" } ?: "") + (s.events?.let { " · $it changes verified" } ?: ""),
                    style = t.caption,
                    color = c.textFaint,
                )
            }
        }
    }
}
