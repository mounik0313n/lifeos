package com.vaultflow.shared

import com.vaultflow.shared.ui.SidebarLayout
import com.vaultflow.shared.ui.kit.NavItem
import com.vaultflow.shared.ui.layoutSidebar
import com.vaultflow.shared.ui.theme.VfIcons
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Desk short sidebar: only the top ids, in order, without group labels; hubs carry their children's counts. */
class SidebarLayoutTest {
    @Test
    fun topIdsInOrderWithHubCounts() {
        val all = listOf(
            NavItem("NOW", "Now", VfIcons.Now, count = 3),
            NavItem("HEALTH", "System", VfIcons.System, count = 2, group = "Library"),
            NavItem("NIGHT", "Night", VfIcons.Moon, group = "Library"),
            NavItem("hub-more", "More", VfIcons.Command),
            NavItem("hub-life", "Life", VfIcons.Sun),
            NavItem("VAULT", "Vault", VfIcons.Vault, group = "Library"),
        )
        val layout = SidebarLayout(
            top = listOf("NOW", "hub-life", "VAULT", "hub-more", "missing"),
            parentOf = mapOf("HEALTH" to "hub-more", "NIGHT" to "hub-more"),
        )
        val items = layoutSidebar(layout, all)
        assertEquals(listOf("NOW", "hub-life", "VAULT", "hub-more"), items.map { it.id })
        assertNull(items.first { it.id == "VAULT" }.group, "group labels are dropped")
        assertEquals(2, items.first { it.id == "hub-more" }.count, "open System incidents show on More")
        assertNull(items.first { it.id == "hub-life" }.count)
        assertEquals(3, items.first { it.id == "NOW" }.count)
    }
}
