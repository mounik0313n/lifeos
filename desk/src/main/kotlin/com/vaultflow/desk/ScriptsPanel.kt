package com.vaultflow.desk

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.vaultflow.shared.engines.DeskScript
import com.vaultflow.shared.ui.ExtraDestination
import com.vaultflow.shared.ui.kit.Banner
import com.vaultflow.shared.ui.kit.ButtonKind
import com.vaultflow.shared.ui.kit.NavItem
import com.vaultflow.shared.ui.kit.SectionHeader
import com.vaultflow.shared.ui.kit.Segmented
import com.vaultflow.shared.ui.kit.Tone
import com.vaultflow.shared.ui.kit.VfButton
import com.vaultflow.shared.ui.kit.VfCard
import com.vaultflow.shared.ui.kit.VfChip
import com.vaultflow.shared.ui.kit.VfDivider
import com.vaultflow.shared.ui.kit.VfIconButton
import com.vaultflow.shared.ui.kit.VfTextField
import com.vaultflow.shared.ui.kit.readableWidth
import com.vaultflow.shared.ui.theme.Vf
import com.vaultflow.shared.ui.theme.VfIcons
import com.vaultflow.shared.ui.theme.VfSize
import com.vaultflow.shared.ui.theme.VfSpace

internal const val DESK_SCRIPTS_ID = "desk-scripts"

internal fun scriptsDestination(content: @Composable () -> Unit) = ExtraDestination(
    nav = NavItem(DESK_SCRIPTS_ID, "Scripts", VfIcons.Command, group = "Desk"),
    title = "Scripts and workspaces",
    subtitle = "The only things the assistant may ask to run · every run needs your approval",
    content = content,
)

/**
 * Slice 8d Scripts tab: the ONLY in-app editor of the EXTERNAL-local allowlist (`run_script` / `open_workspace`).
 * The model can only name an id listed here; the program, fixed arguments (one per line, no shell) and working
 * folder are the owner's. Every run still needs an approval card that shows this exact command.
 */
@Composable
internal fun ScriptsPanel(controller: DeskController) {
    var scripts by remember { mutableStateOf(controller.scripts()) }
    var errors by remember { mutableStateOf<List<String>>(emptyList()) }
    ScriptsScreen(
        scripts = scripts,
        errors = errors,
        onSave = { next ->
            errors = controller.saveScripts(next)
            if (errors.isEmpty()) scripts = controller.scripts()
            errors.isEmpty()
        },
    )
}

/** Stateless Scripts screen (also rendered by the UI selftest). [onSave] returns true when the list was saved. */
@Composable
internal fun ScriptsScreen(scripts: List<DeskScript>, errors: List<String>, onSave: (List<DeskScript>) -> Boolean) {
    var id by remember { mutableStateOf("") }
    var kind by remember { mutableStateOf(DeskScript.KIND_SCRIPT) }
    var program by remember { mutableStateOf("") }
    var argLines by remember { mutableStateOf("") }
    var dir by remember { mutableStateOf("") }
    var timeout by remember { mutableStateOf("60") }
    val c = Vf.colors

    Column(
        Modifier.readableWidth().fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = VfSpace.huge),
        verticalArrangement = Arrangement.spacedBy(VfSpace.m),
    ) {
        Banner(
            "No shells (cmd, powershell, ...). Output is never read or logged; only the exit code is kept.",
            tone = Tone.INFO,
            icon = VfIcons.Shield,
            title = "The assistant can only ask to run an id from this list",
        )
        SectionHeader("Allowlist", count = scripts.size)
        VfCard {
            if (scripts.isEmpty()) {
                Text("None configured, so the assistant cannot run anything.", style = Vf.type.bodySmall, color = c.textMuted)
            }
            scripts.forEachIndexed { i, s ->
                if (i > 0) VfDivider(Modifier.padding(vertical = VfSpace.s))
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(s.id, style = Vf.type.bodyStrong, color = c.text)
                            Spacer(Modifier.width(VfSpace.s))
                            VfChip(s.kind, tone = if (s.kind == DeskScript.KIND_WORKSPACE) Tone.INFO else Tone.ACCENT)
                            Spacer(Modifier.width(VfSpace.xs))
                            VfChip("${s.timeoutSec}s", icon = VfIcons.Clock)
                        }
                        Text(s.command.joinToString(" "), style = Vf.type.mono, color = c.textMuted, modifier = Modifier.padding(top = VfSpace.xxs))
                        Text("in ${s.workingDir}", style = Vf.type.caption, color = c.textFaint)
                    }
                    VfIconButton(VfIcons.Close, "Remove ${s.id}", { onSave(scripts.filter { it !== s }) }, size = VfSize.controlS)
                }
            }
        }
        SectionHeader("Add or replace")
        VfCard {
            Column(verticalArrangement = Arrangement.spacedBy(VfSpace.s)) {
                Segmented(
                    options = listOf(DeskScript.KIND_SCRIPT to "Script", DeskScript.KIND_WORKSPACE to "Workspace"),
                    selected = kind,
                    onSelect = { kind = it },
                )
                VfTextField(id, { id = it.trim().lowercase() }, placeholder = "build_site", label = "Id (a-z 0-9 _ -)")
                VfTextField(program, { program = it }, placeholder = "C:\\tools\\build.cmd", label = "Program (absolute path)", modifier = Modifier.fillMaxWidth())
                VfTextField(argLines, { argLines = it }, placeholder = "--release", label = "Arguments, one per line (fixed)", singleLine = false, modifier = Modifier.fillMaxWidth())
                VfTextField(dir, { dir = it }, placeholder = "C:\\Dev\\site", label = "Working folder (absolute)", modifier = Modifier.fillMaxWidth())
                VfTextField(timeout, { timeout = it.filter(Char::isDigit).take(4) }, placeholder = "60", label = "Timeout seconds")
                Row(Modifier.padding(top = VfSpace.xs)) {
                    VfButton("Save", {
                        val entry = DeskScript(
                            id = id,
                            kind = kind,
                            command = listOf(program.trim()) + argLines.lines().map { it.trim() }.filter { it.isNotEmpty() },
                            workingDir = dir.trim(),
                            timeoutSec = timeout.toIntOrNull() ?: 60,
                        )
                        if (onSave(scripts.filter { !(it.id == entry.id && it.kind == entry.kind) } + entry)) {
                            id = ""
                            program = ""
                            argLines = ""
                        }
                    }, kind = ButtonKind.PRIMARY, icon = VfIcons.Check)
                }
                for (e in errors) Text(e, style = Vf.type.bodySmall, color = c.danger)
            }
        }
    }
}
