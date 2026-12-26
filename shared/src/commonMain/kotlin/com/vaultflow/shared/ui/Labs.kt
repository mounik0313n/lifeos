package com.vaultflow.shared.ui

import androidx.compose.runtime.staticCompositionLocalOf

/**
 * Settings → Labs (device-local UI pref, OFF by default; never an event): hides the half-done extras from
 * navigation (sidebar, hubs, phone segments). The screens keep working and stay reachable by id (deep links,
 * selftests); only the entry points are hidden.
 */
object Labs {
    /** Local MCP, Skill map, Takeout import (Desk Connectors), Scripts. */
    val DESTINATION_IDS: Set<String> = setOf("desk_mcp", SKILLS_DESTINATION_ID, "desk-connectors", "desk-scripts")

    fun visible(id: String, labsOn: Boolean): Boolean = labsOn || id !in DESTINATION_IDS
}

/** Whether Labs entries are shown (provided by [VaultFlowApp]). */
val LocalVfLabs = staticCompositionLocalOf { false }
