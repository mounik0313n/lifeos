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

/** Settings → Security: key status, last migration, lock settings, Lock now. */
@Composable
internal fun SecurityPanel(security: DeskSecurity) {
    val s by security.status.collectAsState()
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Security", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        Text("Database key: ${s.keyMode}", style = MaterialTheme.typography.bodyMedium)
        Text("Key protection: ${s.keyProtection}", style = MaterialTheme.typography.bodyMedium)
        Text(
            "Last migration: ${s.migration}" + (s.migrationMs?.let { " ($it ms)" } ?: "") + (s.events?.let { " · $it events verified" } ?: ""),
            style = MaterialTheme.typography.bodySmall,
        )
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Switch(checked = s.requireUnlock, onCheckedChange = { security.setRequireUnlock(it) })
            Text("App lock (asks for your Windows password)")
        }
        Text(
            "Off by default. PIN / Windows Hello is not supported yet: turn this on only if you sign in to Windows with a password. " +
                "When on: locks on start and after ${security.lock.idleTimeoutMs / 60_000} min idle, and health / money items ask again " +
                "when the last unlock is older than ${security.lock.sensitiveReauthMs / 60_000} min. The database stays encrypted either way.",
            style = MaterialTheme.typography.bodySmall,
        )
        if (s.noLockFlag) Text("--no-lock is set: locking is off for this run (automation only).", color = MaterialTheme.colorScheme.error)
        if (s.requireUnlock && !s.noLockFlag) OutlinedButton(onClick = { security.lock.lockNow() }) { Text("Lock now") }
    }
}
