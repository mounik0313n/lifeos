package com.vaultflow.desk

import com.vaultflow.desk.mcp.DESK_MCP_ID
import com.vaultflow.desk.sync.DESK_SYNC_ID
import com.vaultflow.shared.health.HEALTH_DESTINATION_ID
import com.vaultflow.shared.money.MONEY_DESTINATION_ID
import com.vaultflow.shared.ui.SETTINGS_ID
import com.vaultflow.shared.ui.SKILLS_DESTINATION_ID
import com.vaultflow.shared.ui.VaultFlowTab
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Short Desk sidebar: 7 top-level items + Settings, and every old destination is still one click away in a hub. */
class DeskNavTest {
    private val everyDestination = VaultFlowTab.entries.map { it.name } + listOf(
        DESK_DASH_ID, DESK_LIFE_ID, DESK_WORK_ID, HEALTH_DESTINATION_ID, DESK_SCRIPTS_ID, DESK_SYNC_ID,
        DESK_CONNECTORS_ID, SKILLS_DESTINATION_ID, DESK_MCP_ID, DESK_RULES_ID, DESK_SECURITY_ID,
        DESK_EXPORT_ID, DESK_VOICE_ID, SETTINGS_ID, com.vaultflow.shared.ui.ACTIVITY_DESTINATION_ID,
    )

    @Test
    fun sidebarIsShortAndEveryDestinationStaysReachable() {
        val top = DeskNav.layout.top
        assertEquals(7, top.size, "top level: $top (+ Settings in the footer)")
        val inHubs = (DeskNav.life + DeskNav.more).map { it.id }
        assertEquals(inHubs.size, inHubs.toSet().size, "no destination listed twice")
        assertTrue(MONEY_DESTINATION_ID !in inHubs && MONEY_DESTINATION_ID !in top, "Money is removed from the UI (owner 2026-12-26)")
        val unreachable = everyDestination.filter { it !in top && it !in inHubs }
        assertTrue(unreachable.isEmpty(), "not reachable from the sidebar or a hub: $unreachable")
        // Every hub child highlights its hub (Settings has its own footer row).
        assertTrue(inHubs.filter { it != SETTINGS_ID }.all { DeskNav.layout.parentOf[it] in setOf(DESK_HUB_LIFE_ID, DESK_HUB_MORE_ID) })
    }

    @Test
    fun labsIdsAreTheDeskExtrasAndStayInTheHubs() {
        // Settings → Labs hides exactly these from navigation (OFF by default); the hubs still list them for Labs ON.
        assertEquals(setOf(DESK_MCP_ID, DESK_CONNECTORS_ID, DESK_SCRIPTS_ID), com.vaultflow.shared.ui.Labs.DESTINATION_IDS)
        assertTrue(com.vaultflow.shared.ui.Labs.visible(SKILLS_DESTINATION_ID, labsOn = false), "the dynamic skill map is always in navigation")
        val inHubs = (DeskNav.life + DeskNav.more).map { it.id }
        assertTrue(inHubs.containsAll(com.vaultflow.shared.ui.Labs.DESTINATION_IDS))
        assertTrue(inHubs.count { !com.vaultflow.shared.ui.Labs.visible(it, labsOn = false) } == 3)
    }

    @Test
    fun hubsListOnlyWiredDestinations() {
        val hubs = DeskNav.hubs(DeskNav.alwaysPresent)
        assertEquals(listOf(DESK_HUB_LIFE_ID, DESK_HUB_MORE_ID), hubs.map { it.nav.id })
    }
}
