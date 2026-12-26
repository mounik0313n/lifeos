package com.vaultflow.shared.engines

import com.vaultflow.shared.skills.SkillCatalog

/**
 * Which project / repo a laptop sample belongs to when no repo root is configured (lane skills-work-real,
 * owner decision 2026-12-26). Pure and deterministic: reads only the app name and the (non-private) window title the
 * WorkSensor already stored; nothing new is recorded. Private-list apps arrive with title = null and never yield one.
 *
 * Shapes it understands (real Windows titles):
 * - JetBrains IDEs (Android Studio `studio64`, IntelliJ `idea64`, PyCharm, …): `lifeos – SkillSignals.kt [lifeos.shared]`
 * - VS Code and its forks: `SkillSignals.kt - lifeos - Visual Studio Code`, `● README.md - lifeos (Workspace) - Cursor`
 * - terminals: `MINGW64:/c/Dev/lifeos`, `C:\Dev\lifeos\shared`, `pwsh - C:\Dev\lifeos`
 */
object WorkContext {
    private val JETBRAINS = setOf(
        "studio64", "studio", "idea64", "idea", "pycharm64", "pycharm", "webstorm64", "webstorm", "clion64", "clion",
        "goland64", "goland", "rider64", "rider", "rustrover64", "datagrip64", "phpstorm64", "fleet",
    )
    private val VSCODE_SUFFIXES = listOf("visual studio code", "vscodium", "cursor", "windsurf", "code - insiders", "code")
    private val VSCODE = setOf("code", "code - insiders", "codium", "vscodium", "cursor", "windsurf")
    /** Terminal apps = the catalogue's apps hinted as shell work (one list, kept in [SkillCatalog.APP_HINTS]). */
    private val TERMINALS: Set<String> by lazy {
        SkillCatalog.APP_HINTS.filterValues { it in SkillCatalog.SHELL_HINTS }.keys + "conhost"
    }

    /** Folder names that are never the project itself. */
    private val GENERIC = setOf(
        "c", "d", "e", "dev", "src", "code", "projects", "repos", "repo", "users", "user", "home", "documents", "desktop",
        "downloads", "workspace", "work", "git", "github", "tmp", "temp", "windows", "system32", "program files",
    )

    /** Every app whose titles name a project (IDE / editor / terminal). */
    fun isCodeApp(app: String): Boolean = WorkBucketing.normalizeApp(app).let { it in JETBRAINS || it in VSCODE || it in TERMINALS }

    /** Lower-case project name for [app] + [title], or null when the title does not name one. */
    fun projectOf(app: String, title: String?): String? {
        if (title.isNullOrBlank()) return null
        val a = WorkBucketing.normalizeApp(app)
        val t = title.trim().trimStart('●', '*', ' ')
        val raw = when (a) {
            in JETBRAINS -> t.split(" \u2013 ", " \u2014 ", " - ").firstOrNull()?.substringBefore(" [")
            in VSCODE -> {
                val parts = t.split(" - ").map { it.trim() }.toMutableList()
                if (parts.size >= 2 && VSCODE_SUFFIXES.any { parts.last().lowercase() == it }) parts.removeAt(parts.lastIndex)
                if (parts.size >= 2) parts.last().removeSuffix("(Workspace)").trim() else null
            }
            in TERMINALS -> pathTail(t)
            else -> null
        }
        return clean(raw)
    }

    /** The first non-generic folder of the first path in [text] (`MINGW64:/c/Dev/lifeos/shared` → `lifeos`). */
    private fun pathTail(text: String): String? {
        val m = Regex("""([A-Za-z]:[\\/][^\s"'<>|]*|/[A-Za-z0-9_.~-]+(?:/[^\s"'<>|]*)?|~/[^\s"'<>|]*)""").find(text) ?: return null
        val parts = m.value.split('\\', '/').map { it.trim() }.filter { it.isNotEmpty() && !it.endsWith(":") && it != "~" }
        // Inside a project the deepest folders are modules (shared, src, …): take the first folder below a generic root.
        val idx = parts.indexOfFirst { it.lowercase() !in GENERIC && !it.contains('.') }
        return if (idx >= 0) parts[idx] else null
    }

    private fun clean(raw: String?): String? {
        val s = raw?.trim()?.lowercase() ?: return null
        if (s.length !in 2..40 || s.count { it == ' ' } > 2) return null
        if (s in GENERIC || s.contains('.') || s.contains(':') || s.contains('\\') || s.contains('/')) return null
        if (!s.any { it.isLetter() }) return null
        return s
    }
}
