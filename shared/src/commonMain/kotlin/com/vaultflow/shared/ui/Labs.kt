package com.vaultflow.shared.ui

import androidx.compose.runtime.staticCompositionLocalOf

/**
 * Settings → Labs (device-local UI pref, OFF by default; never an event): hides the half-done extras from
 * navigation (sidebar, hubs, phone segments). The screens keep working and stay reachable by id (deep links,
 * selftests); only the entry points are hidden.
 */
object Labs {
    /**
     * Local MCP, Takeout import (Desk Connectors), Scripts. The skill map left Labs on 2026-12-26 (skill-map-dynamic:
     * it now grows from real data and the owner asked for it in navigation).
     */
    val DESTINATION_IDS: Set<String> = setOf("desk_mcp", "desk-connectors", "desk-scripts")

    fun visible(id: String, labsOn: Boolean): Boolean = labsOn || id !in DESTINATION_IDS
}

/** Whether Labs entries are shown (provided by [VaultFlowApp]). */
val LocalVfLabs = staticCompositionLocalOf { false }
