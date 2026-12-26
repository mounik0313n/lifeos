package com.vaultflow.desk

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.vaultflow.shared.connectors.takeout.TakeoutArchiveReader
import com.vaultflow.shared.connectors.takeout.TakeoutImportSummary
import com.vaultflow.shared.connectors.takeout.TakeoutImporter
import com.vaultflow.shared.connectors.takeout.TakeoutOptions
import com.vaultflow.shared.connectors.takeout.TakeoutWatch
import com.vaultflow.shared.store.DayPlanService
import com.vaultflow.shared.store.VaultFlowRuntime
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
import com.vaultflow.shared.ui.kit.readableWidth
import com.vaultflow.shared.ui.theme.VfIcons
import java.io.File
import java.util.Properties
import javax.swing.JFileChooser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal const val DESK_CONNECTORS_ID = "desk-connectors"

internal fun takeoutDestination(model: TakeoutDeskModel) = ExtraDestination(
    nav = NavItem(DESK_CONNECTORS_ID, "Import", VfIcons.Database, group = "Desk"),
    title = "Import",
    subtitle = "Bring in your Google Tasks, Calendar, Keep, Fit and Contacts from a Takeout file",
) { TakeoutPanel(model) }

internal data class TakeoutUiState(
    val busy: Boolean = false,
    val message: String? = null,
    val history: List<TakeoutImportSummary> = emptyList(),
    val undoable: Set<String> = emptySet(),
    val includeContactDetails: Boolean = false,
    val watchFolder: String? = null,
    val pendingExports: List<String> = emptyList(),
)

/**
 * Settings → Connectors → "Import from Google Takeout" (offline Google bridge). Reads the picked .zip / folder with
 * [TakeoutArchiveReader] (zip-slip + size caps), hands the text files to the shared [TakeoutImporter] (every write is
 * an EventStore event; provenance IMPORT, never USER) and shows the summary card with "Undo import".
 * Optional watch folder: every [WATCH_INTERVAL_MS] new `takeout-*.zip` files are OFFERED (tray notice), never
 * imported automatically. Only device-local state is written here (`takeout.properties` in the profile folder).
 */
internal class TakeoutDeskModel(
    private val runtime: VaultFlowRuntime,
    private val scope: CoroutineScope,
    profileDir: File,
    private val notices: DeskNotices,
) {
    private val propsFile = File(profileDir, "takeout.properties")
    private val _state = MutableStateFlow(TakeoutUiState())
    val state: StateFlow<TakeoutUiState> = _state.asStateFlow()
    @Volatile private var importer: TakeoutImporter? = null

    init {
        val p = loadProps()
        _state.value = _state.value.copy(watchFolder = p.getProperty(KEY_WATCH)?.takeIf { it.isNotBlank() })
        scope.launch { refresh() }
        scope.launch { watchLoop() }
    }

    private suspend fun importer(): TakeoutImporter = importer ?: runtime.awaitReady().let { r ->
        TakeoutImporter(r.database, r.eventStore, { System.currentTimeMillis() }).also { importer = it }
    }

    suspend fun refresh() {
        val imp = importer()
        val (history, undoable) = withContext(Dispatchers.IO) {
            val h = imp.history()
            h to h.filter { !it.undone && imp.canUndo(it.importId) }.map { it.importId }.toSet()
        }
        _state.value = _state.value.copy(history = history, undoable = undoable)
    }

    fun setIncludeContactDetails(on: Boolean) {
        _state.value = _state.value.copy(includeContactDetails = on)
    }

    /** Runs on the AWT event thread (Compose click). */
    fun chooseAndImport() {
        val chooser = JFileChooser().apply {
            dialogTitle = "Pick a Google Takeout .zip or extracted folder"
            fileSelectionMode = JFileChooser.FILES_AND_DIRECTORIES
        }
        if (chooser.showOpenDialog(null) == JFileChooser.APPROVE_OPTION) importFrom(chooser.selectedFile)
    }

    fun chooseWatchFolder() {
        val chooser = JFileChooser().apply {
            dialogTitle = "Folder where your browser saves Takeout downloads"
            fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
        }
        if (chooser.showOpenDialog(null) != JFileChooser.APPROVE_OPTION) return
        val folder = chooser.selectedFile.absolutePath
        val p = loadProps()
        p.setProperty(KEY_WATCH, folder)
        // Exports already there when the folder is chosen are not "new".
        p.setProperty(KEY_SEEN, TakeoutWatch.newExports(File(folder), emptySet()).joinToString(SEP) { it.absolutePath })
        saveProps(p)
        _state.value = _state.value.copy(watchFolder = folder, pendingExports = emptyList())
    }

    fun stopWatching() {
        val p = loadProps()
        p.remove(KEY_WATCH)
        saveProps(p)
        _state.value = _state.value.copy(watchFolder = null, pendingExports = emptyList())
    }

    fun importFrom(source: File) {
        if (_state.value.busy) return
        _state.value = _state.value.copy(busy = true, message = "Reading the export...")
        scope.launch {
            val msg = runCatching {
                val read = withContext(Dispatchers.IO) { TakeoutArchiveReader.read(source) }
                val summary = importer().import(read.files, TakeoutOptions(_state.value.includeContactDetails), read.rejectedCount)
                if (summary.eventsAdded + summary.eventsRemoved > 0) {
                    runCatching { runtime.replanToday(DayPlanService.TRIGGER_FIXED_ADDED) }
                }
                runtime.refreshState()
                markSeen(source)
                when {
                    summary.error != null -> "Import failed and was rolled back (${summary.error})."
                    read.files.isEmpty() -> "No Tasks, Calendar, Keep, Fit or Contacts files found in that export."
                    else -> "Imported ${summary.added} new rows (${summary.alreadyImported} were already here)."
                }
            }.getOrElse { "Import failed (${it::class.simpleName})." }
            refresh()
            _state.value = _state.value.copy(busy = false, message = msg, pendingExports = _state.value.pendingExports - source.absolutePath)
        }
    }

    fun undo(importId: String) {
        if (_state.value.busy) return
        _state.value = _state.value.copy(busy = true)
        scope.launch {
            val r = runCatching { importer().undoImport(importId) }.getOrNull()
            runCatching { runtime.replanToday(DayPlanService.TRIGGER_FIXED_ADDED) }
            runtime.refreshState()
            refresh()
            _state.value = _state.value.copy(
                busy = false,
                message = r?.let { "Undo import: ${it.undone} changes reverted" + if (it.conflicts + it.refused > 0) ", ${it.conflicts + it.refused} could not be." else "." }
                    ?: "Undo failed.",
            )
        }
    }

    private suspend fun watchLoop() {
        while (true) {
            val folder = _state.value.watchFolder
            if (folder != null) {
                val seen = loadProps().getProperty(KEY_SEEN).orEmpty().split(SEP).filter { it.isNotBlank() }.toSet()
                val fresh = withContext(Dispatchers.IO) { TakeoutWatch.newExports(File(folder), seen) }
                    .map { it.absolutePath }.filter { it !in _state.value.pendingExports }
                if (fresh.isNotEmpty()) {
                    _state.value = _state.value.copy(pendingExports = _state.value.pendingExports + fresh)
                    notices.post(DeskNotice("Google Takeout export found", "Open Desk → Connectors to import it (nothing is imported until you say so).", DeskNotice.Kind.INFO))
                }
            }
            delay(WATCH_INTERVAL_MS)
        }
    }

    private fun markSeen(source: File) {
        val p = loadProps()
        val seen = p.getProperty(KEY_SEEN).orEmpty().split(SEP).filter { it.isNotBlank() }.toMutableSet()
        seen += source.absolutePath
        p.setProperty(KEY_SEEN, seen.toList().takeLast(200).joinToString(SEP))
        saveProps(p)
    }

    private fun loadProps(): Properties = Properties().also { p ->
        runCatching { if (propsFile.isFile) propsFile.inputStream().use { p.load(it) } }
    }

    private fun saveProps(p: Properties) {
        runCatching { propsFile.outputStream().use { p.store(it, "VaultFlow Google Takeout bridge (device-local)") } }
    }

    companion object {
        const val WATCH_INTERVAL_MS = 5 * 60_000L
        private const val KEY_WATCH = "watch.folder"
        private const val KEY_SEEN = "watch.seen"
        private const val SEP = "|"
    }
}

@Composable
internal fun TakeoutPanel(model: TakeoutDeskModel) {
    val s by model.state.collectAsState()
    LaunchedEffect(Unit) { model.refresh() }
    val c = com.vaultflow.shared.ui.theme.Vf.colors
    val t = com.vaultflow.shared.ui.theme.Vf.type
    val sp = com.vaultflow.shared.ui.theme.VfSpace
    // Kit styling (screens audit 2026-12-26): one primary action, quiet secondary actions, plain words.
    LazyColumn(
        modifier = Modifier.readableWidth().fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(sp.s),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = sp.huge),
    ) {
        item(key = "how") {
            VfCard {
                Text("Import from Google", style = t.title, color = c.text)
                Text(
                    "Go to takeout.google.com, pick Tasks, Calendar, Keep, Fit and Contacts, download the .zip, then import it here. " +
                        "Nothing signs in to Google. Imported text is kept apart from what you typed yourself.",
                    style = t.bodySmall,
                    color = c.textMuted,
                    modifier = Modifier.padding(top = sp.xxs),
                )
                Row(Modifier.padding(top = sp.m), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(sp.s)) {
                    VfButton(if (s.busy) "Importing…" else "Import a Takeout file", { model.chooseAndImport() }, kind = ButtonKind.PRIMARY, icon = VfIcons.Plus, enabled = !s.busy)
                    VfChip(
                        if (s.includeContactDetails) "Phone numbers and emails: included" else "Phone numbers and emails: left out",
                        selected = s.includeContactDetails,
                        outlined = !s.includeContactDetails,
                        onClick = { model.setIncludeContactDetails(!s.includeContactDetails) },
                    )
                }
                s.message?.let { Banner(it, tone = Tone.INFO, modifier = Modifier.padding(top = sp.s)) }
            }
        }
        item(key = "watch") {
            VfCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Watch a folder", style = t.bodyStrong, color = c.text)
                        Text(s.watchFolder?.let { "Watching $it for new Takeout files" } ?: "Off. Pick your Downloads folder to import new exports with one tap.", style = t.caption, color = c.textFaint)
                    }
                    VfButton(if (s.watchFolder == null) "Choose folder" else "Change", { model.chooseWatchFolder() }, kind = ButtonKind.GHOST, compact = true)
                    if (s.watchFolder != null) VfButton("Stop", { model.stopWatching() }, kind = ButtonKind.GHOST, compact = true)
                }
            }
        }
        items(s.pendingExports, key = { "p:$it" }) { path ->
            VfCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("New export: ${File(path).name}", style = t.bodyStrong, color = c.text, modifier = Modifier.weight(1f))
                    VfButton("Import", { model.importFrom(File(path)) }, kind = ButtonKind.PRIMARY, compact = true, enabled = !s.busy)
                }
            }
        }
        if (s.history.isNotEmpty()) item(key = "hist-h") { SectionHeader("Imports", count = s.history.size) }
        items(s.history, key = { "h:" + it.importId }) { h ->
            VfCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("${IstFormatter.formatTime(h.at)} · ${h.added} new" + if (h.undone) " · undone" else "", style = t.bodyStrong, color = c.text)
                        Text(summaryLine(h), style = t.caption, color = c.textMuted)
                    }
                    if (h.importId in s.undoable) VfButton("Undo import", { model.undo(h.importId) }, kind = ButtonKind.GHOST, compact = true, enabled = !s.busy)
                }
            }
        }
        item(key = "note") {
            Text(
                "Live Gmail and Drive are not possible offline. A Takeout file is a snapshot: import a new one to refresh.",
                style = t.caption,
                color = c.textFaint,
                modifier = Modifier.padding(top = sp.s),
            )
        }
    }
}

private fun summaryLine(h: TakeoutImportSummary): String = buildString {
    append("Tasks ${h.tasksAdded} · Keep notes ${h.notesAdded} · Calendar +${h.eventsAdded}")
    if (h.eventsRemoved > 0) append("/-${h.eventsRemoved}")
    append(" · Fit days ${h.fitDays} · People ${h.peopleAdded}")
    append(" · already here ${h.alreadyImported}")
    if (h.eventsSkipped > 0) append(" · skipped ${h.eventsSkipped} all-day or cancelled")
    if (h.filesRejected > 0) append(" · ${h.filesRejected} files not read")
    if (h.unknownTimeZones > 0) append(" · ${h.unknownTimeZones} with no time zone (read as India time)")
    h.error?.let { append(" · failed: $it") }
}
