package com.vaultflow.shared.engines

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Desk device-local settings (Slice 6). Stored as plain JSON in the Desk profile dir
 * (`desk-settings.json`); NOT event-sourced, NOT synced. Every field has a default so a partial
 * or older file still loads.
 */
@Serializable
data class DeskSettings(
    val hotkey: String = "Ctrl+Alt+Space",
    /** Absolute paths of git working trees to attribute work to (repo = folder name). */
    val repoRoots: List<String> = emptyList(),
    /** Apps (process names, e.g. `keepass`) whose window titles are hashed before storage. */
    val privateApps: List<String> = emptyList(),
    /** Distraction keys: matched against app names, and against browser window titles. */
    val distractionApps: List<String> = listOf("youtube", "reddit", "x.com"),
    val browserApps: List<String> = listOf("chrome", "msedge", "firefox", "brave", "opera", "vivaldi"),
    val quietHoursStart: String = "22:30",
    val quietHoursEnd: String = "06:30",
    val maxNudgesPerDay: Int = 3,
    val driftThresholdMin: Int = 10,
    val sampleIntervalSec: Int = 30,
    /**
     * Slice 8d EXTERNAL-local allowlist (`run_script` / `open_workspace`), set by the owner in the Desk Scripts
     * tab. Ships EMPTY: with nothing configured both tools are hidden from the planner and every id is denied.
     */
    val scripts: List<DeskScript> = emptyList(),
    /** UI theme override from the Settings screen: `system` | `light` | `dark`. */
    val theme: String = DeskSettingsCodec.THEME_DEFAULT,
    /** Settings → Labs: show the early extras (Local MCP, Skill map, Takeout import, Scripts) in navigation. */
    val labs: Boolean = false,
)

/**
 * One allowlisted EXTERNAL-local action. The model only ever names [id]; [command] (program + fixed args, no
 * shell) and [workingDir] are the owner's.
 */
@Serializable
data class DeskScript(
    val id: String,
    /** `script` (run_script) | `workspace` (open_workspace). */
    val kind: String = KIND_SCRIPT,
    val command: List<String>,
    val workingDir: String,
    val timeoutSec: Int = 60,
) {
    companion object {
        const val KIND_SCRIPT = "script"
        const val KIND_WORKSPACE = "workspace"
    }
}

data class DeskSettingsLoad(
    val settings: DeskSettings,
    val errors: List<String>,
)

/** Pure JSON codec + validation for [DeskSettings]. Invalid values fall back to defaults. */
object DeskSettingsCodec {
    const val FILE_NAME = "desk-settings.json"

    /** Hard cap from ARCHITECTURE §10/§21: at most 3 proactive nudges per day. */
    const val MAX_NUDGES_CAP = 3

    const val THEME_SYSTEM = "system"

    /** Dark-first (owner, futuristic pass): new profiles start dark; the saved choice wins. */
    const val THEME_DEFAULT = "dark"
    val THEMES = setOf(THEME_SYSTEM, "light", "dark")

    private val json = Json {
        prettyPrint = true
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    fun encode(settings: DeskSettings): String = json.encodeToString(DeskSettings.serializer(), settings)

    fun decode(text: String): DeskSettingsLoad {
        val raw = try {
            json.decodeFromString(DeskSettings.serializer(), text)
        } catch (e: Exception) {
            return DeskSettingsLoad(DeskSettings(), listOf("settings file is not valid JSON; using defaults (${e::class.simpleName})"))
        }
        return validate(raw)
    }

    fun validate(raw: DeskSettings): DeskSettingsLoad {
        val defaults = DeskSettings()
        val errors = mutableListOf<String>()
        var s = raw
        if (HotkeyParser.parse(s.hotkey) == null) {
            errors += "hotkey '${s.hotkey}' is not valid; using ${defaults.hotkey}"
            s = s.copy(hotkey = defaults.hotkey)
        }
        if (parseHhMm(s.quietHoursStart) == null) {
            errors += "quietHoursStart '${s.quietHoursStart}' is not HH:mm; using ${defaults.quietHoursStart}"
            s = s.copy(quietHoursStart = defaults.quietHoursStart)
        }
        if (parseHhMm(s.quietHoursEnd) == null) {
            errors += "quietHoursEnd '${s.quietHoursEnd}' is not HH:mm; using ${defaults.quietHoursEnd}"
            s = s.copy(quietHoursEnd = defaults.quietHoursEnd)
        }
        if (s.maxNudgesPerDay !in 0..MAX_NUDGES_CAP) {
            errors += "maxNudgesPerDay must be 0..$MAX_NUDGES_CAP; clamped"
            s = s.copy(maxNudgesPerDay = s.maxNudgesPerDay.coerceIn(0, MAX_NUDGES_CAP))
        }
        if (s.driftThresholdMin !in 1..240) {
            errors += "driftThresholdMin must be 1..240; using ${defaults.driftThresholdMin}"
            s = s.copy(driftThresholdMin = defaults.driftThresholdMin)
        }
        if (s.sampleIntervalSec !in 5..300) {
            errors += "sampleIntervalSec must be 5..300; using ${defaults.sampleIntervalSec}"
            s = s.copy(sampleIntervalSec = defaults.sampleIntervalSec)
        }
        // Slice 8d: an invalid script entry is DROPPED (never "fixed up"), with a reason.
        val seen = mutableSetOf<String>()
        val scripts = s.scripts.filter { sc ->
            val why = scriptError(sc) ?: if (!seen.add("${sc.kind}:${sc.id}")) "duplicate id" else null
            if (why != null) errors += "script '${sc.id.take(40)}' ignored: $why"
            why == null
        }
        if (scripts.size != s.scripts.size) s = s.copy(scripts = scripts)
        if (s.theme !in THEMES) {
            errors += "theme '${s.theme.take(20)}' is not system/light/dark; using dark"
            s = s.copy(theme = THEME_DEFAULT)
        }
        return DeskSettingsLoad(s, errors)
    }

    private val SCRIPT_ID = Regex("^[a-z][a-z0-9_-]{0,31}$")

    /** Program names that are shells / script hosts: running one would turn fixed args into arbitrary code. */
    val SHELL_PROGRAMS = setOf(
        "cmd", "powershell", "pwsh", "bash", "sh", "zsh", "wsl", "wscript", "cscript", "mshta", "python", "python3",
        "py", "node", "perl", "ruby", "rundll32", "regsvr32", "conhost", "start",
    )

    /** Null when [sc] is an acceptable allowlist entry. Path checks that need a filesystem happen at run time. */
    fun scriptError(sc: DeskScript): String? {
        if (!SCRIPT_ID.matches(sc.id)) return "id must be lowercase a-z0-9_- (max 32)"
        if (sc.kind != DeskScript.KIND_SCRIPT && sc.kind != DeskScript.KIND_WORKSPACE) return "kind must be script|workspace"
        if (sc.command.isEmpty() || sc.command.size > 16 || sc.command.any { it.isBlank() || it.length > 400 }) return "command must be 1-16 non-empty parts"
        if (programName(sc.command.first()) in SHELL_PROGRAMS) return "shell interpreters are not allowed"
        if (sc.command.drop(1).any { it.equals("/c", true) || it.equals("/k", true) || it.equals("-c", true) || it.equals("-command", true) }) {
            return "shell switches are not allowed"
        }
        if (sc.workingDir.isBlank() || !isAbsolutePath(sc.workingDir)) return "workingDir must be an absolute path"
        if (sc.timeoutSec !in 1..3600) return "timeoutSec must be 1..3600"
        return null
    }

    /** `C:\x\Tool.EXE` → `tool`. */
    fun programName(path: String): String =
        path.trim().replace('\\', '/').substringAfterLast('/').lowercase().removeSuffix(".exe").removeSuffix(".com")

    fun isAbsolutePath(p: String): Boolean =
        p.startsWith("/") || p.startsWith("\\\\") || (p.length >= 3 && p[0].isLetter() && p[1] == ':' && (p[2] == '\\' || p[2] == '/'))

    fun sensorConfig(s: DeskSettings): WorkSensorConfig = WorkSensorConfig(
        sampleIntervalSec = s.sampleIntervalSec,
        privateApps = s.privateApps.map(WorkBucketing::normalizeApp).toSet(),
    )

    fun driftConfig(s: DeskSettings): DriftConfig = DriftConfig(
        distractionKeys = s.distractionApps.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet(),
        browserApps = s.browserApps.map(WorkBucketing::normalizeApp).toSet(),
        thresholdMin = s.driftThresholdMin,
        maxNudgesPerDay = s.maxNudgesPerDay.coerceIn(0, MAX_NUDGES_CAP),
        quietStartMin = parseHhMm(s.quietHoursStart) ?: DriftConfig.DEFAULT_QUIET_START,
        quietEndMin = parseHhMm(s.quietHoursEnd) ?: DriftConfig.DEFAULT_QUIET_END,
    )

    /** "HH:mm" → minute of day, or null. */
    fun parseHhMm(text: String): Int? {
        val parts = text.trim().split(':')
        if (parts.size != 2) return null
        val h = parts[0].toIntOrNull() ?: return null
        val m = parts[1].toIntOrNull() ?: return null
        if (h !in 0..23 || m !in 0..59) return null
        return h * 60 + m
    }
}

/** A Win32 global hotkey: `MOD_*` flags + virtual-key code. Parsing is pure; registration is in `desk`. */
data class HotkeySpec(
    val ctrl: Boolean,
    val alt: Boolean,
    val shift: Boolean,
    val win: Boolean,
    val keyName: String,
    val virtualKey: Int,
) {
    /** `MOD_ALT=1`, `MOD_CONTROL=2`, `MOD_SHIFT=4`, `MOD_WIN=8`, plus `MOD_NOREPEAT=0x4000`. */
    val win32Modifiers: Int
        get() = (if (alt) 0x1 else 0) or (if (ctrl) 0x2 else 0) or (if (shift) 0x4 else 0) or
            (if (win) 0x8 else 0) or 0x4000

    override fun toString(): String = buildList {
        if (ctrl) add("Ctrl")
        if (alt) add("Alt")
        if (shift) add("Shift")
        if (win) add("Win")
        add(keyName)
    }.joinToString("+")
}

object HotkeyParser {
    /** Parses e.g. `Ctrl+Alt+Space`. Requires ≥ 1 modifier and exactly one key. */
    fun parse(text: String): HotkeySpec? {
        val parts = text.split('+').map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.size < 2) return null
        var ctrl = false
        var alt = false
        var shift = false
        var win = false
        var key: Pair<String, Int>? = null
        for (p in parts) {
            when (p.lowercase()) {
                "ctrl", "control" -> ctrl = true
                "alt" -> alt = true
                "shift" -> shift = true
                "win", "windows", "meta" -> win = true
                else -> {
                    if (key != null) return null
                    key = virtualKey(p) ?: return null
                }
            }
        }
        val k = key ?: return null
        if (!(ctrl || alt || shift || win)) return null
        return HotkeySpec(ctrl, alt, shift, win, k.first, k.second)
    }

    private fun virtualKey(name: String): Pair<String, Int>? {
        val n = name.lowercase()
        return when {
            n == "space" -> "Space" to 0x20
            n == "enter" || n == "return" -> "Enter" to 0x0D
            n.length == 1 && n[0] in 'a'..'z' -> n.uppercase() to (0x41 + (n[0] - 'a'))
            n.length == 1 && n[0] in '0'..'9' -> n to (0x30 + (n[0] - '0'))
            n.startsWith("f") && n.drop(1).toIntOrNull() in 1..12 -> "F${n.drop(1).toInt()}" to (0x6F + n.drop(1).toInt())
            else -> null
        }
    }
}

/** A configured git working tree resolved to its current branch. */
data class RepoHead(
    val name: String,
    val branch: String?,
)

object GitHead {
    /** `.git/HEAD` content → branch (`ref: refs/heads/x` → `x`), or `detached@<sha7>`, or null. */
    fun parseHead(content: String): String? {
        val line = content.trim().lineSequence().firstOrNull()?.trim().orEmpty()
        if (line.startsWith("ref:")) {
            val ref = line.removePrefix("ref:").trim()
            return ref.removePrefix("refs/heads/").ifEmpty { null }
        }
        if (line.length >= 7 && line.all { it in '0'..'9' || it in 'a'..'f' }) return "detached@${line.take(7)}"
        return null
    }

    /** `.git` FILE content (worktrees/submodules: `gitdir: <path>`) → that path, or null. */
    fun parseGitDirPointer(content: String): String? {
        val line = content.trim().lineSequence().firstOrNull()?.trim().orEmpty()
        return if (line.startsWith("gitdir:")) line.removePrefix("gitdir:").trim().ifEmpty { null } else null
    }

    /**
     * The repo whose folder name appears as a whole token in [title] (case-insensitive). Longest
     * name wins, so `lifeos-desk` beats `lifeos`. Window titles of IDEs/editors carry the project
     * folder name (e.g. `Main.kt - lifeos - Visual Studio Code`).
     */
    fun matchRepo(title: String, repos: List<RepoHead>): RepoHead? {
        if (repos.isEmpty()) return null
        val tokens = title.lowercase().split(Regex("[^a-z0-9._-]+")).filter { it.isNotEmpty() }.toSet()
        return repos.sortedByDescending { it.name.length }.firstOrNull { it.name.lowercase() in tokens }
    }
}
