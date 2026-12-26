package com.vaultflow.desk

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import com.vaultflow.desk.mcp.DESK_MCP_ID
import com.vaultflow.desk.sync.DESK_SYNC_ID
import com.vaultflow.shared.health.HEALTH_DESTINATION_ID
import com.vaultflow.shared.money.MONEY_DESTINATION_ID
import com.vaultflow.shared.ui.ExtraDestination
import com.vaultflow.shared.ui.Labs
import com.vaultflow.shared.ui.LocalVfLabs
import com.vaultflow.shared.ui.LocalVfNavigate
import com.vaultflow.shared.ui.SETTINGS_ID
import com.vaultflow.shared.ui.SKILLS_DESTINATION_ID
import com.vaultflow.shared.ui.SidebarLayout
import com.vaultflow.shared.ui.VaultFlowTab
import com.vaultflow.shared.ui.kit.ListRow
import com.vaultflow.shared.ui.kit.NavItem
import com.vaultflow.shared.ui.kit.readableWidth
import com.vaultflow.shared.ui.theme.Vf
import com.vaultflow.shared.ui.theme.VfIcons
import com.vaultflow.shared.ui.theme.VfSize
import com.vaultflow.shared.ui.theme.VfSpace

internal const val DESK_HUB_LIFE_ID = "desk-hub-life"
internal const val DESK_HUB_MORE_ID = "desk-hub-more"
internal const val DESK_LIFE_ID = "desk-life"

/**
 * Desk sidebar: 7 top-level items (Now · Plan · Inbox · Ask · Life · Vault · More) + Settings in the footer.
 * Life and More are plain list pages; every destination keeps its id, so `initialExtraId`, selftests,
 * banners ("Fix" → System) and [LocalVfNavigate] still reach it directly.
 */
internal object DeskNav {
    data class Entry(val id: String, val label: String, val caption: String, val icon: ImageVector)

    val life = listOf(
        Entry(LifeUiPreview.DESK_DASH_ID, "Dashboard", "Today across health, money, work and skills", VfIcons.Activity),
        Entry(DESK_LIFE_ID, "Life", "Areas, routines and the coach", VfIcons.Target),
        Entry(HEALTH_DESTINATION_ID, "My health", "Profile, vitals, medicines and check-ins", VfIcons.Activity),
        Entry(MONEY_DESTINATION_ID, "Money", "Spending from your UPI messages", VfIcons.Database),
        Entry(VaultFlowTab.GOALS.name, "Goals & habits", "What you are working towards", VfIcons.Target),
        Entry(SKILLS_DESTINATION_ID, "Skills", "Skill map, gaps and this week's practice", VfIcons.Sparkle),
        Entry(DESK_WORK_ID, "Work", "Where your laptop time went today", VfIcons.Clock),
    )

    val more = listOf(
        Entry(VaultFlowTab.TODAY.name, "More for today", "Other options, up next and the Morning briefing", VfIcons.Sun),
        Entry(VaultFlowTab.HEALTH.name, "System", "Checks, problems and repairs", VfIcons.System),
        Entry(VaultFlowTab.NIGHT.name, "Night", "Overnight prep, Morning Pack and backups", VfIcons.Moon),
        Entry(DESK_CONNECTORS_ID, "Connectors", "Google Takeout and other imports", VfIcons.Database),
        Entry(DESK_SYNC_ID, "Sync", "Phone and laptop, on Wi-Fi or Tailscale · end-to-end encrypted", VfIcons.Link),
        Entry(DESK_RULES_ID, "Rules", "When something happens, do something", VfIcons.Flag),
        Entry(DESK_SCRIPTS_ID, "Scripts", "Laptop scripts the assistant may ask to run", VfIcons.Command),
        Entry(DESK_MCP_ID, "Local MCP", "Let other apps on this laptop use VaultFlow", VfIcons.Command),
        Entry(DESK_VOICE_ID, "Voice", "Offline speech in and out", VfIcons.Mic),
        Entry(DESK_EXPORT_ID, "Export my data", "Readable copy of your vault", VfIcons.Archive),
        Entry(DESK_SECURITY_ID, "Security", "App lock and the database key", VfIcons.Shield),
        Entry(SETTINGS_ID, "Settings", "Appearance, device and storage", VfIcons.Settings),
    )

    val layout = SidebarLayout(
        top = listOf(
            VaultFlowTab.NOW.name, VaultFlowTab.PLAN.name, VaultFlowTab.INBOX.name, VaultFlowTab.ASK.name,
            DESK_HUB_LIFE_ID, VaultFlowTab.VAULT.name, DESK_HUB_MORE_ID,
        ),
        // Settings keeps its own footer row, so it is not mapped to More.
        parentOf = life.associate { it.id to DESK_HUB_LIFE_ID } + more.filter { it.id != SETTINGS_ID }.associate { it.id to DESK_HUB_MORE_ID },
    )

    /** The two hub pages; [present] = ids this build actually wires (Voice / Export are optional). */
    fun hubs(present: Set<String>): List<ExtraDestination> = listOf(
        hub(DESK_HUB_LIFE_ID, "Life", "Health, money, goals, skills and work", VfIcons.Sun, life, present),
        hub(DESK_HUB_MORE_ID, "More", "Today, system, sync, connectors and settings", VfIcons.Command, more, present),
    )

    private fun hub(id: String, title: String, subtitle: String, icon: ImageVector, entries: List<Entry>, present: Set<String>) = ExtraDestination(
        nav = NavItem(id, title, icon),
        title = title,
        subtitle = subtitle,
    ) { HubList(entries.filter { it.id in present }) }

    /** Ids of the core tabs plus Settings, which every build has. */
    val alwaysPresent: Set<String> = VaultFlowTab.entries.map { it.name }.toSet() + SETTINGS_ID
}

@Composable
private fun HubList(entries: List<DeskNav.Entry>) {
    val navigate = LocalVfNavigate.current
    val labs = LocalVfLabs.current // Settings → Labs: early extras hidden from the hubs unless on
    val c = Vf.colors
    Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).readableWidth(),
        verticalArrangement = Arrangement.spacedBy(VfSpace.s),
    ) {
        for (e in entries.filter { Labs.visible(it.id, labs) }) {
            ListRow(
                title = e.label,
                subtitle = e.caption,
                leading = { Icon(e.icon, contentDescription = null, tint = c.textMuted, modifier = Modifier.size(VfSize.iconL)) },
                trailing = { Icon(VfIcons.ChevronRight, contentDescription = null, tint = c.textFaint, modifier = Modifier.size(VfSize.iconL)) },
                onClick = { navigate(e.id) },
            )
        }
    }
}
