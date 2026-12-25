package com.vaultflow.desk

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.vaultflow.shared.engines.DeskScript

/**
 * Slice 8d Scripts tab: the ONLY in-app editor of the EXTERNAL-local allowlist (`run_script` / `open_workspace`).
 * The model can only name an id listed here; the program, fixed arguments (one per line, no shell) and working
 * folder are the owner's. Every run still needs an approval card that shows this exact command.
 */
@Composable
internal fun ScriptsPanel(controller: DeskController) {
    var scripts by remember { mutableStateOf(controller.scripts()) }
    var id by remember { mutableStateOf("") }
    var kind by remember { mutableStateOf(DeskScript.KIND_SCRIPT) }
    var program by remember { mutableStateOf("") }
    var argLines by remember { mutableStateOf("") }
    var dir by remember { mutableStateOf("") }
    var timeout by remember { mutableStateOf("60") }
    var errors by remember { mutableStateOf<List<String>>(emptyList()) }

    fun save(next: List<DeskScript>) {
        errors = controller.saveScripts(next)
        if (errors.isEmpty()) scripts = controller.scripts()
    }

    Column(Modifier.padding(16.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Scripts and workspaces", style = MaterialTheme.typography.titleMedium)
        Text(
            "The assistant can only ask to run an id from this list, and every run waits for your approval. " +
                "No shells (cmd, powershell, ...). Output is never read or logged; only the exit code is kept.",
            style = MaterialTheme.typography.bodySmall,
        )
        if (scripts.isEmpty()) Text("None configured, so the assistant cannot run anything.")
        for (s in scripts) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("${s.id} (${s.kind}): ${s.command.joinToString(" ")}  in ${s.workingDir}  ${s.timeoutSec}s", Modifier.weight(1f))
                TextButton(onClick = { save(scripts.filter { it !== s }) }) { Text("Remove") }
            }
        }
        Text("Add", style = MaterialTheme.typography.titleSmall)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(selected = kind == DeskScript.KIND_SCRIPT, onClick = { kind = DeskScript.KIND_SCRIPT }, label = { Text("Script") })
            FilterChip(selected = kind == DeskScript.KIND_WORKSPACE, onClick = { kind = DeskScript.KIND_WORKSPACE }, label = { Text("Workspace") })
        }
        OutlinedTextField(id, { id = it.trim().lowercase() }, label = { Text("Id (a-z 0-9 _ -)") }, singleLine = true)
        OutlinedTextField(program, { program = it }, label = { Text("Program (absolute path, e.g. C:\\tools\\build.cmd)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(argLines, { argLines = it }, label = { Text("Arguments, one per line (fixed)") }, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(dir, { dir = it }, label = { Text("Working folder (absolute)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(timeout, { timeout = it.filter(Char::isDigit).take(4) }, label = { Text("Timeout seconds") }, singleLine = true)
        Button(onClick = {
            val entry = DeskScript(
                id = id,
                kind = kind,
                command = listOf(program.trim()) + argLines.lines().map { it.trim() }.filter { it.isNotEmpty() },
                workingDir = dir.trim(),
                timeoutSec = timeout.toIntOrNull() ?: 60,
            )
            save(scripts.filter { !(it.id == entry.id && it.kind == entry.kind) } + entry)
            if (errors.isEmpty()) {
                id = ""
                program = ""
                argLines = ""
            }
        }) { Text("Save") }
        for (e in errors) Text(e, color = MaterialTheme.colorScheme.error)
    }
}
