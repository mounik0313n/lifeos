package com.vaultflow.desk

import com.sun.jna.Native
import com.sun.jna.Platform
import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinNT
import com.sun.jna.platform.win32.WinUser
import com.sun.jna.ptr.IntByReference
import com.vaultflow.shared.engines.ForegroundSample
import com.vaultflow.shared.engines.ForegroundWindowProbe
import com.vaultflow.shared.engines.GitHead
import com.vaultflow.shared.engines.RepoHead
import com.vaultflow.shared.engines.WorkBucketing
import java.io.File

/**
 * Windows foreground-window probe (Slice 6, ARCHITECTURE §17) over JNA:
 * `GetForegroundWindow` → `GetWindowTextW`; `GetWindowThreadProcessId` → `OpenProcess`
 * (`PROCESS_QUERY_LIMITED_INFORMATION`) → `QueryFullProcessImageNameW`; idle from
 * `GetLastInputInfo` vs `GetTickCount` (32-bit, wrap-safe). Read-only; no hooks, no injection.
 * Returns null on non-Windows or when there is no foreground window (e.g. locked screen).
 */
internal class JnaForegroundWindowProbe : ForegroundWindowProbe {
    override fun sample(): ForegroundSample? {
        if (!Platform.isWindows()) return null
        val user32 = User32.INSTANCE
        val hwnd = user32.GetForegroundWindow() ?: return null
        val len = user32.GetWindowTextLength(hwnd).coerceIn(0, MAX_TITLE)
        val titleBuf = CharArray(len + 1)
        user32.GetWindowText(hwnd, titleBuf, titleBuf.size)
        val title = Native.toString(titleBuf)

        val pid = IntByReference()
        user32.GetWindowThreadProcessId(hwnd, pid)
        val app = processName(pid.value) ?: "unknown"

        val lii = WinUser.LASTINPUTINFO()
        val idleMs = if (user32.GetLastInputInfo(lii)) {
            (Kernel32.INSTANCE.GetTickCount().toLong() - lii.dwTime.toLong()) and 0xFFFF_FFFFL
        } else {
            0L
        }
        return ForegroundSample(app = app, title = title, idleMs = idleMs)
    }

    private fun processName(pid: Int): String? {
        if (pid == 0) return null
        val kernel32 = Kernel32.INSTANCE
        val handle = kernel32.OpenProcess(WinNT.PROCESS_QUERY_LIMITED_INFORMATION, false, pid) ?: return null
        return try {
            val buf = CharArray(1024)
            val size = IntByReference(buf.size)
            if (kernel32.QueryFullProcessImageName(handle, 0, buf, size)) {
                WorkBucketing.normalizeApp(String(buf, 0, size.value))
            } else {
                null
            }
        } finally {
            kernel32.CloseHandle(handle)
        }
    }

    private companion object {
        const val MAX_TITLE = 1024
    }
}

/**
 * Reads `.git/HEAD` of each configured repo root (no `git` process). Supports worktrees and
 * submodules whose `.git` is a `gitdir:` pointer file. Repo name = root folder name.
 */
internal class GitHeadReader(private val roots: () -> List<String>) {
    fun heads(): List<RepoHead> = roots().mapNotNull { path ->
        val root = File(path)
        if (!root.isDirectory) return@mapNotNull null
        RepoHead(name = root.name, branch = readBranch(root))
    }

    private fun readBranch(root: File): String? = runCatching {
        val dotGit = File(root, ".git")
        val gitDir = when {
            dotGit.isDirectory -> dotGit
            dotGit.isFile -> GitHead.parseGitDirPointer(dotGit.readText(Charsets.UTF_8))
                ?.let { p -> File(p).let { if (it.isAbsolute) it else File(root, p) } }
            else -> null
        } ?: return@runCatching null
        val head = File(gitDir, "HEAD")
        if (head.isFile) GitHead.parseHead(head.readText(Charsets.UTF_8)) else null
    }.getOrNull()
}
