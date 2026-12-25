package com.vaultflow.desk

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.vaultflow.desk.security.DeskSecurity
import com.vaultflow.shared.export.ExportOptions
import com.vaultflow.shared.export.ExportService
import com.vaultflow.shared.export.SensitiveClass
import com.vaultflow.shared.ui.ExtraDestination
import com.vaultflow.shared.ui.kit.Banner
import com.vaultflow.shared.ui.kit.ButtonKind
import com.vaultflow.shared.ui.kit.NavItem
import com.vaultflow.shared.ui.kit.SectionHeader
import com.vaultflow.shared.ui.kit.Tone
import com.vaultflow.shared.ui.kit.VfButton
import com.vaultflow.shared.ui.kit.VfCard
import com.vaultflow.shared.ui.kit.VfCheck
import com.vaultflow.shared.ui.kit.readableWidth
import com.vaultflow.shared.ui.theme.Vf
import com.vaultflow.shared.ui.theme.VfIcons
import com.vaultflow.shared.ui.theme.VfSpace
import java.io.File
import javax.swing.JFileChooser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal const val DESK_EXPORT_ID = "desk-export"

/** Settings-area "Export my data" destination (Desk group, next to Security). */
internal fun exportDestination(export: ExportService, security: DeskSecurity) = ExtraDestination(
    nav = NavItem(DESK_EXPORT_ID, "Export my data", VfIcons.Archive, group = "Desk"),
    title = "Export my data",
    subtitle = "Your whole vault as CSV + JSONL files you can open anywhere. No lock-in.",
) { ExportPanel(export, security) }

/**
 * Desk Export (product review pick #5): plaintext warning, sensitive checkboxes (all OFF), folder picker,
 * one button. Re-auth is asked when the owner turned the app lock on (same gate as opening money items).
 */
@Composable
internal fun ExportPanel(export: ExportService, security: DeskSecurity) {
    val scope = rememberCoroutineScope()
    var folder by remember { mutableStateOf<File?>(null) }
    var include by remember { mutableStateOf(emptySet<SensitiveClass>()) }
    var busy by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    Column(Modifier.fillMaxWidth().readableWidth(), verticalArrangement = Arrangement.spacedBy(VfSpace.s)) {
        Banner(
            "These files are NOT encrypted. Anyone who can open the folder can read them. Keys, sync secrets, backups and model files are never exported.",
            tone = Tone.WARNING,
            title = "Plain files",
            icon = VfIcons.Warning,
        )
        SectionHeader("Sensitive data", caption = "Left out unless you tick it")
        VfCard {
            for ((cls, label) in listOf(
                SensitiveClass.MONEY to "Include money (UPI payments, categories, budgets)",
                SensitiveClass.HEALTH to "Include health (body, medical, sleep, food)",
                SensitiveClass.INTIMATE to "Include intimate (journal, mood)",
            )) {
                val on = cls in include
                Row(Modifier.fillMaxWidth().padding(vertical = VfSpace.xxs), verticalAlignment = Alignment.CenterVertically) {
                    VfCheck(on, { include = if (on) include - cls else include + cls }, label)
                    Text("  $label", style = Vf.type.body, color = Vf.colors.text)
                }
            }
        }
        SectionHeader("Where", caption = "A new vaultflow-export-<date> folder is created inside it")
        VfCard {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(folder?.absolutePath ?: "No folder chosen", style = Vf.type.body, color = Vf.colors.textMuted, modifier = Modifier.weight(1f))
                VfButton("Choose folder…", { pickFolder()?.let { folder = it } }, icon = VfIcons.Database, compact = true)
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(VfSpace.s), verticalAlignment = Alignment.CenterVertically) {
            VfButton(
                if (busy) "Exporting…" else "Export my data",
                {
                    val target = folder ?: return@VfButton
                    busy = true
                    error = null
                    result = null
                    scope.launch {
                        try {
                            if (!security.lock.authorizeSensitive(REAUTH_SENSITIVITY)) {
                                error = "Unlock to export"
                                return@launch
                            }
                            val r = withContext(Dispatchers.IO) { export.export(target, ExportOptions(include), System.currentTimeMillis()) }
                            val rows = r.report.files.values.sum()
                            result = "Exported ${r.report.files.size} files ($rows rows) to ${r.folder.absolutePath}"
                        } catch (t: Throwable) {
                            error = "Export failed: " + (t.message ?: t::class.simpleName ?: "error")
                        } finally {
                            busy = false
                        }
                    }
                },
                kind = ButtonKind.PRIMARY,
                icon = VfIcons.Archive,
                enabled = folder != null && !busy,
            )
        }
        result?.let { Banner(it, tone = Tone.SUCCESS, icon = VfIcons.Check) }
        error?.let { Banner(it, tone = Tone.DANGER, icon = VfIcons.Warning) }
    }
}

private fun pickFolder(): File? {
    val chooser = JFileChooser().apply {
        fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
        dialogTitle = "Export my data to…"
        isAcceptAllFileFilterUsed = false
    }
    return if (chooser.showOpenDialog(null) == JFileChooser.APPROVE_OPTION) chooser.selectedFile else null
}

/** Export holds money / health: the same re-auth as opening a money item (only when the lock is on). */
private const val REAUTH_SENSITIVITY = "money"
