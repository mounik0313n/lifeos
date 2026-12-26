package com.vaultflow.desk

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import com.vaultflow.desk.mcp.DESK_MCP_ID
import com.vaultflow.desk.sync.DESK_SYNC_ID
import com.vaultflow.shared.health.HEALTH_DESTINATION_ID
import com.vaultflow.shared.ui.ExtraDestination
import com.vaultflow.shared.ui.Labs
import com.vaultflow.shared.ui.LocalVfLabs
import com.vaultflow.shared.ui.LocalVfNavigate
import com.vaultflow.shared.ui.SETTINGS_ID
import com.vaultflow.shared.ui.SKILLS_DESTINATION_ID
import com.vaultflow.shared.ui.SidebarLayout
import com.vaultflow.shared.ui.VaultFlowTab
import com.vaultflow.shared.ui.kit.HubTile
import com.vaultflow.shared.ui.kit.SectionHeader
import com.vaultflow.shared.ui.kit.TileGrid
import com.vaultflow.shared.ui.kit.NavItem
import com.vaultflow.shared.ui.kit.readableWidth
import com.vaultflow.shared.ui.theme.Vf
import com.vaultflow.shared.ui.theme.VfIcons
import com.vaultflow.shared.ui.theme.VfSize
import com.vaultflow.shared.ui.theme.VfSpace

internal const val DESK_HUB_LIFE_ID = "desk-hub-life"
internal const val DESK_HUB_MORE_ID = "desk-hub-more"
internal const val DESK_LIFE_ID = "desk-life"
internal const val DESK_DASH_ID = "desk-dashboard"

/**
 * Desk sidebar: 7 top-level items (Now · Plan · Inbox · Ask · Life · Vault · More) + Settings in the footer.
 * Life and More are plain list pages; every destination keeps its id, so `initialExtraId`, selftests,
 * banners ("Fix" → System) and [LocalVfNavigate] still reach it directly.
 */
internal object DeskNav {
    data class Entry(val id: String, val label: String, val caption: String, val icon: ImageVector)

    val life = listOf(
        Entry(DESK_DASH_ID, "Dashboard", "Today across health, work and skills", VfIcons.Activity),
        Entry(DESK_LIFE_ID, "Areas & coach", "Meds, food, routines and the coach", VfIcons.Sun),
        Entry(HEALTH_DESTINATION_ID, "My health", "Profile, vitals, medicines and check-ins", VfIcons.Heart),
        Entry(VaultFlowTab.GOALS.name, "Goals & habits", "What you are working towards", VfIcons.Target),
        Entry(SKILLS_DESTINATION_ID, "Skills", "Grows from your tasks, goals and laptop work", VfIcons.Sparkle),
        Entry(DESK_WORK_ID, "Work", "Where your laptop time went today", VfIcons.Briefcase),
    )

    val more = listOf(
        Entry(VaultFlowTab.TODAY.name, "More for today", "Up next, other options and the morning briefing", VfIcons.Sun),
        Entry(VaultFlowTab.HEALTH.name, "System", "Checks, problems and repairs", VfIcons.System),
        Entry(VaultFlowTab.NIGHT.name, "Night", "Review the day, tomorrow's draft and overnight prep", VfIcons.Moon),
        Entry(DESK_CONNECTORS_ID, "Import", "Bring in Google Takeout files", VfIcons.Database),
        Entry(DESK_SYNC_ID, "Sync", "Keep your phone and this laptop in step", VfIcons.Link),
        Entry(DESK_RULES_ID, "Rules", "Your own rules: when this happens, remind me", VfIcons.Flag),
        Entry(com.vaultflow.shared.ui.ACTIVITY_DESTINATION_ID, "Activity", "What happened, day by day", VfIcons.Activity),
        Entry(DESK_SCRIPTS_ID, "Scripts", "Laptop scripts Saathi may ask to run", VfIcons.Command),
        Entry(DESK_MCP_ID, "Local MCP", "Let other apps on this laptop use ${com.vaultflow.shared.AppBrand.NAME}", VfIcons.Command),
        Entry(DESK_VOICE_ID, "Voice", "Offline speech in and out", VfIcons.Mic),
        Entry(DESK_EXPORT_ID, "Export my data", "Readable copy of your vault", VfIcons.Archive),
        Entry(DESK_SECURITY_ID, "Security", "App lock and how your data is protected", VfIcons.Shield),
        Entry(SETTINGS_ID, "Settings", "Language, appearance and storage", VfIcons.Settings),
    )

    val layout = SidebarLayout(
        top = listOf(
            VaultFlowTab.NOW.name, VaultFlowTab.PLAN.name, VaultFlowTab.INBOX.name, VaultFlowTab.ASK.name,
            DESK_HUB_LIFE_ID, VaultFlowTab.VAULT.name, DESK_HUB_MORE_ID,
        ),
        // Settings keeps its own footer row, so it is not mapped to More.
        parentOf = life.associate { it.id to DESK_HUB_LIFE_ID } + more.filter { it.id != SETTINGS_ID }.associate { it.id to DESK_HUB_MORE_ID },
    )

    /**
     * The two hub pages; [present] = ids this build actually wires (Voice / Export are optional).
     * [lifeTop] = the Life bento drawn above the Life tiles (visual revamp 2026-12-26); null = tiles only.
     */
    fun hubs(present: Set<String>, lifeTop: (@Composable () -> Unit)? = null): List<ExtraDestination> = listOf(
        hub(DESK_HUB_LIFE_ID, "Life", "Goals, habits, health, sleep, skills and work at a glance", VfIcons.Sun, life, present, lifeTop),
        hub(DESK_HUB_MORE_ID, "More", "Sync, backups, system checks and settings", VfIcons.Command, more, present, null),
    )

    private fun hub(id: String, title: String, subtitle: String, icon: ImageVector, entries: List<Entry>, present: Set<String>, top: (@Composable () -> Unit)?) = ExtraDestination(
        nav = NavItem(id, title, icon),
        title = title,
        subtitle = subtitle,
    ) { HubGrid(entries.filter { it.id in present }, top) }

    /** Ids of the core tabs plus Settings, which every build has. */
    val alwaysPresent: Set<String> = VaultFlowTab.entries.map { it.name }.toSet() + SETTINGS_ID
}

/** Hub page (visual revamp 2026-12-26): optional [top] content (Life bento), then a grid of tiles with one-line captions. */
@Composable
private fun HubGrid(entries: List<DeskNav.Entry>, top: (@Composable () -> Unit)?) {
    val navigate = LocalVfNavigate.current
    val labs = LocalVfLabs.current // Settings → Labs: early extras hidden from the hubs unless on
    Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).readableWidth().padding(bottom = VfSpace.huge),
        verticalArrangement = Arrangement.spacedBy(VfSpace.m),
    ) {
        if (top != null) {
            top()
            SectionHeader("Open")
        }
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val cols = if (maxWidth >= 900.dp) 4 else 3
            TileGrid(entries.filter { Labs.visible(it.id, labs) }, cols) { e, m ->
                HubTile(e.label, e.caption, e.icon, onClick = { navigate(e.id) }, modifier = m)
            }
        }
    }
}
