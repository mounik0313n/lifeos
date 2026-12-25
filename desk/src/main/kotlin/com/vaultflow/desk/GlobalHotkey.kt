package com.vaultflow.desk

import com.sun.jna.Native
import com.sun.jna.Platform
import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef
import com.sun.jna.platform.win32.WinUser
import com.vaultflow.shared.engines.HotkeySpec
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * System-wide hotkey via Win32 `RegisterHotKey` (thread-bound, `hWnd = NULL`) on a dedicated daemon
 * thread that pumps `GetMessage` until `WM_QUIT`. `WM_HOTKEY` → [onPressed] (called on that thread;
 * the callback must hand off to the UI). Registration fails if another app owns the combination.
 */
internal class GlobalHotkey(
    private val spec: HotkeySpec,
    private val onPressed: () -> Unit,
) {
    @Volatile private var threadId: Int = 0

    /** Win32 error of the last failed registration (1409 = ERROR_HOTKEY_ALREADY_REGISTERED), else 0. */
    @Volatile var lastError: Int = 0
        private set
    private var thread: Thread? = null

    /** Starts the message thread; returns true iff `RegisterHotKey` succeeded. */
    fun start(timeoutMs: Long = 3_000): Boolean {
        if (!Platform.isWindows()) return false
        val registered = CompletableFuture<Boolean>()
        val t = Thread({
            val user32 = User32.INSTANCE
            threadId = Kernel32.INSTANCE.GetCurrentThreadId()
            val ok = user32.RegisterHotKey(null, HOTKEY_ID, spec.win32Modifiers, spec.virtualKey)
            lastError = if (ok) 0 else Native.getLastError()
            registered.complete(ok)
            if (!ok) return@Thread
            try {
                val msg = WinUser.MSG()
                while (user32.GetMessage(msg, null, 0, 0) > 0) {
                    if (msg.message == WinUser.WM_HOTKEY && msg.wParam.toInt() == HOTKEY_ID) {
                        runCatching { onPressed() }
                    }
                }
            } finally {
                user32.UnregisterHotKey(null, HOTKEY_ID)
            }
        }, "vf-hotkey").apply { isDaemon = true }
        thread = t
        t.start()
        return runCatching { registered.get(timeoutMs, TimeUnit.MILLISECONDS) }.getOrDefault(false)
    }

    /** Posts `WM_QUIT` to the message thread (which unregisters) and waits briefly for it. */
    fun stop() {
        val id = threadId
        if (id != 0) {
            User32.INSTANCE.PostThreadMessage(id, WinUser.WM_QUIT, WinDef.WPARAM(0), WinDef.LPARAM(0))
        }
        thread?.join(2_000)
        thread = null
    }

    private companion object {
        const val HOTKEY_ID = 0x5646 // "VF"
    }
}
