package com.vaultflow.desk

import com.vaultflow.shared.engines.DeskSettings
import com.vaultflow.shared.engines.DeskSettingsCodec
import com.vaultflow.shared.engines.DeskSettingsLoad
import com.vaultflow.shared.model.NodeId
import java.io.File

/** Desk profile dir: `%APPDATA%\VaultFlow` by default, or `--profile <dir>` (tests / manual checks). */
internal object DeskProfile {
    fun resolve(args: Array<String>): File {
        val idx = args.indexOf("--profile")
        val dir = if (idx >= 0 && idx + 1 < args.size) File(args[idx + 1]) else defaultDir()
        return dir.apply { mkdirs() }
    }

    private fun defaultDir(): File {
        val os = System.getProperty("os.name").lowercase()
        val base = when {
            os.contains("win") -> System.getenv("APPDATA")?.let(::File)
                ?: File(System.getProperty("user.home"), ".vaultflow")
            os.contains("mac") -> File(System.getProperty("user.home"), "Library/Application Support")
            else -> System.getenv("XDG_DATA_HOME")?.let(::File)
                ?: File(System.getProperty("user.home"), ".local/share")
        }
        return File(base, "VaultFlow")
    }

    fun loadOrCreateNodeId(profileDir: File): String {
        val nodeFile = File(profileDir, "node_id.txt")
        val existing = if (nodeFile.exists()) nodeFile.readText(Charsets.UTF_8).trim() else ""
        if (NodeId.isValid(existing)) return existing
        val created = NodeId.generate()
        nodeFile.writeText(created, Charsets.UTF_8)
        return created
    }
}

/**
 * Device-local Desk settings file (`desk-settings.json` in the profile dir). Missing file → the
 * defaults are written so the owner has something to edit. A broken file is never overwritten.
 */
internal class DeskSettingsStore(profileDir: File) {
    val file = File(profileDir, DeskSettingsCodec.FILE_NAME)

    fun load(): DeskSettingsLoad {
        if (!file.exists()) {
            val defaults = DeskSettings()
            runCatching { file.writeText(DeskSettingsCodec.encode(defaults), Charsets.UTF_8) }
            return DeskSettingsLoad(defaults, emptyList())
        }
        val text = runCatching { file.readText(Charsets.UTF_8) }.getOrElse {
            return DeskSettingsLoad(DeskSettings(), listOf("cannot read ${file.name}; using defaults"))
        }
        return DeskSettingsCodec.decode(text)
    }

    /**
     * Slice 8d: writes [settings] (validated first; nothing is written when invalid). Used by the Scripts tab, the
     * ONLY place the EXTERNAL-local allowlist is edited from the app. Returns the validation errors.
     */
    fun save(settings: DeskSettings): List<String> {
        val checked = DeskSettingsCodec.validate(settings)
        if (checked.errors.isNotEmpty()) return checked.errors
        val tmp = File(file.parentFile, file.name + ".tmp")
        return runCatching {
            tmp.writeText(DeskSettingsCodec.encode(checked.settings), Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(tmp.readText(Charsets.UTF_8), Charsets.UTF_8)
                tmp.delete()
            }
            emptyList<String>()
        }.getOrElse { listOf("cannot write ${file.name}") }
    }
}
