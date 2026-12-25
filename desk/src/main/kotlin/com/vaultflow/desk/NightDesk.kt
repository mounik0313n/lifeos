package com.vaultflow.desk

import com.vaultflow.shared.backup.DeskBackupService
import com.vaultflow.shared.brain.llm.BrainControl
import com.vaultflow.shared.night.BrainControlNightSession
import com.vaultflow.shared.night.NightWiring
import com.vaultflow.shared.store.DbKey
import com.vaultflow.shared.store.VaultFlowDatabase
import java.io.File

/**
 * Slice 9b Desk Night Mind wiring: age backup of `<profile>/vaultflow.db` into `<profile>/backups/`
 * (identity in `<profile>/backup-identity.txt`), the local brain as the Reader's LLM session for step D
 * (started for the step and stopped again if Desk launched it), and the 23:30–05:00 IST window watcher.
 * Embedder (C) and Reflex trainer (G) are not installed until Slice 9a: those steps report `unavailable`.
 */
internal fun deskNightWiring(
    profileDir: File,
    brainControl: BrainControl,
    database: () -> VaultFlowDatabase,
    autoWindow: Boolean = true,
    dbKey: () -> DbKey = { DbKey.DEV }, // H1: Main passes DeskSecurity.databaseKey (DPAPI-wrapped raw key)
): NightWiring = NightWiring(
    backup = DeskBackupService(profileDir, File(profileDir, DESK_DB_FILE), database, dbKey = dbKey),
    brainSession = BrainControlNightSession(brainControl),
    autoWindow = autoWindow,
)

internal const val DESK_DB_FILE = "vaultflow.db"
