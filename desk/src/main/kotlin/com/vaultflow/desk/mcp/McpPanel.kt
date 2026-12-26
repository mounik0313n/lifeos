package com.vaultflow.desk.mcp

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.vaultflow.shared.mcp.McpServer
import com.vaultflow.shared.ui.ExtraDestination
import com.vaultflow.shared.ui.kit.ButtonKind
import com.vaultflow.shared.ui.kit.Gap
import com.vaultflow.shared.ui.kit.NavItem
import com.vaultflow.shared.ui.kit.SectionHeader
import com.vaultflow.shared.ui.kit.VfButton
import com.vaultflow.shared.ui.kit.VfCard
import com.vaultflow.shared.ui.kit.readableWidth
import com.vaultflow.shared.ui.theme.Vf
import com.vaultflow.shared.ui.theme.VfRadius
import com.vaultflow.shared.ui.theme.VfSize
import com.vaultflow.shared.ui.theme.VfSpace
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
    val c = Vf.colors
    val cmdText = cmd.joinToString(" ") { if (it.contains(' ')) "\"$it\"" else it }
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).readableWidth(), verticalArrangement = Arrangement.spacedBy(VfSpace.m)) {
        VfCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Server", style = Vf.type.title, color = c.text)
                    Text(
                        "OFF by default. When on, a local MCP client may start VaultFlow with --mcp (stdin/stdout only, no network " +
                            "socket). It sees only your own data (text from notes / notifications shows as [from note]) and every change " +
                            "it asks for waits in Ask → Approvals until you approve it.",
                        style = Vf.type.bodySmall,
                        color = c.textMuted,
                    )
                }
                Spacer(Modifier.width(VfSpace.l))
                Switch(checked = enabled, onCheckedChange = { on ->
                    store.save(McpSettings(enabled = on))
                    enabled = on
                })
            }
        }
        VfCard {
            SectionHeader("Command line") {
                VfButton("Copy command", { copy(cmdText) }, compact = true)
                VfButton("Copy client config (JSON)", { copy(config) }, kind = ButtonKind.GHOST, compact = true)
            }
            CodeBlock(cmdText)
            Gap(VfSpace.s)
            CodeBlock(config)
            Gap(VfSpace.s)
            Text("Tools: ${com.vaultflow.shared.brain.SkillRegistry.MCP_TOOLS.joinToString(", ")} · protocol ${McpServer.SUPPORTED_VERSIONS.first()}", style = Vf.type.caption, color = c.textFaint)
        }
        VfCard {
            SectionHeader("Recent calls", caption = "ids only") {
                VfButton("Refresh", { log = readLog(profileDir) }, kind = ButtonKind.GHOST, icon = VfIcons.Refresh, compact = true)
            }
            if (log.isEmpty()) Text("No MCP calls yet.", style = Vf.type.bodySmall, color = c.textMuted)
            for (l in log) Text(l, style = Vf.type.mono, color = c.textMuted)
        }
    }
}

/** Monospace text on the sunken surface (command line, JSON config). */
@Composable
private fun CodeBlock(text: String) {
    val c = Vf.colors
    Text(
        text,
        style = Vf.type.mono,
        color = c.text,
        modifier = Modifier.fillMaxWidth().clip(VfRadius.m).background(c.sunken).border(VfSize.hairline, c.border, VfRadius.m).padding(VfSpace.m),
    )
}

private fun copy(text: String) {
    runCatching { Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(text), null) }
}

private fun readLog(profileDir: File): List<String> =
    runCatching { File(profileDir, "mcp-log.txt").readLines(Charsets.UTF_8).takeLast(15).reversed() }.getOrDefault(emptyList())
