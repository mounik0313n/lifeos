package com.vaultflow.desk.mcp

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.vaultflow.shared.mcp.McpServer
import com.vaultflow.shared.ui.ExtraDestination
import com.vaultflow.shared.ui.kit.NavItem
import com.vaultflow.shared.ui.theme.VfIcons
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.io.File

internal const val DESK_MCP_ID = "desk_mcp"

internal fun mcpDestination(content: @Composable () -> Unit) = ExtraDestination(
    nav = NavItem(DESK_MCP_ID, "Local MCP", VfIcons.Command, group = "Desk"),
    title = "Local MCP",
    subtitle = "Let a local AI app (stdio only) read your own data and PROPOSE changes you approve",
    content = content,
)

/** Command line a local MCP client should run for this profile (jpackage sets `jpackage.app-path` to the exe). */
internal fun mcpCommandLine(profileDir: File): List<String> {
    val exe = System.getProperty("jpackage.app-path")?.takeIf { it.isNotBlank() } ?: "C:\\Dev\\VaultFlow\\VaultFlow.exe"
    return listOf(exe, DeskMcp.FLAG, "--profile", profileDir.absolutePath)
}

internal fun mcpClientConfigJson(cmd: List<String>): String {
    fun q(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
    return "{\n  \"mcpServers\": {\n    \"vaultflow\": {\n      \"command\": ${q(cmd.first())},\n      \"args\": [${cmd.drop(1).joinToString(", ") { q(it) }}]\n    }\n  }\n}"
}

/** Desk Settings → Local MCP: the OFF-by-default switch, the command line / client config to copy, recent calls. */
@Composable
internal fun McpPanel(profileDir: File) {
    val store = remember(profileDir) { McpSettingsStore(profileDir) }
    var enabled by remember { mutableStateOf(store.load().enabled) }
    val cmd = remember(profileDir) { mcpCommandLine(profileDir) }
    val config = remember(cmd) { mcpClientConfigJson(cmd) }
    var log by remember { mutableStateOf(readLog(profileDir)) }
    Column(Modifier.fillMaxSize().padding(16.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Local MCP server", style = MaterialTheme.typography.titleMedium)
                Text(
                    "OFF by default. When on, a local MCP client may start VaultFlow with --mcp (stdin/stdout only, no network " +
                        "socket). It sees only your own data (text from notes / notifications shows as [from note]) and every change " +
                        "it asks for waits in Ask → Approvals until you approve it.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Switch(checked = enabled, onCheckedChange = { on ->
                store.save(McpSettings(enabled = on))
                enabled = on
            })
        }
        Text("Command line", style = MaterialTheme.typography.titleSmall)
        Text(cmd.joinToString(" ") { if (it.contains(' ')) "\"$it\"" else it }, style = MaterialTheme.typography.bodySmall)
        Row {
            TextButton(onClick = { copy(cmd.joinToString(" ") { if (it.contains(' ')) "\"$it\"" else it }) }) { Text("Copy command") }
            TextButton(onClick = { copy(config) }) { Text("Copy client config (JSON)") }
        }
        Text(config, style = MaterialTheme.typography.bodySmall)
        Text("Tools: ${com.vaultflow.shared.brain.SkillRegistry.MCP_TOOLS.joinToString(", ")} · protocol ${McpServer.SUPPORTED_VERSIONS.first()}", style = MaterialTheme.typography.bodySmall)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Recent calls (ids only)", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
            TextButton(onClick = { log = readLog(profileDir) }) { Text("Refresh") }
        }
        if (log.isEmpty()) Text("No MCP calls yet.", style = MaterialTheme.typography.bodySmall)
        for (l in log) Text(l, style = MaterialTheme.typography.bodySmall)
    }
}

private fun copy(text: String) {
    runCatching { Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(text), null) }
}

private fun readLog(profileDir: File): List<String> =
    runCatching { File(profileDir, "mcp-log.txt").readLines(Charsets.UTF_8).takeLast(15).reversed() }.getOrDefault(emptyList())
