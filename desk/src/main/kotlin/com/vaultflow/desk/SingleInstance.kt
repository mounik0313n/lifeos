package com.vaultflow.desk

import com.vaultflow.shared.store.ProfileLock
import java.awt.Frame
import java.awt.GraphicsEnvironment
import java.io.File
import javax.swing.JOptionPane
import javax.swing.SwingUtilities

/**
 * Desk single-instance guard (QA-05). [acquireOrExit] returns the profile lock for the first launch; a second
 * launch on the same profile asks the first to come to front, says "VaultFlow is already running" and exits 0
 * BEFORE touching the node id, the DB, the hotkey, the reminders or llama-server.
 */
object SingleInstance {
    const val ALREADY_RUNNING = "Saathi is already running"

    fun acquireOrExit(profileDir: File, exit: (Int) -> Nothing): ProfileLock {
        val lock = ProfileLock.tryAcquire(profileDir)
        if (lock == null) {
            ProfileLock.requestFocus(profileDir)
            println("VF_SINGLE_INSTANCE: $ALREADY_RUNNING (profile lock held) — asked it to come to front")
            if (!GraphicsEnvironment.isHeadless()) {
                runCatching {
                    JOptionPane.showMessageDialog(null, "$ALREADY_RUNNING. Its window was brought to front.", com.vaultflow.shared.AppBrand.NAME, JOptionPane.INFORMATION_MESSAGE)
                }
            }
            exit(0)
        }
        lock.watchFocusRequests { SwingUtilities.invokeLater(::bringToFront) }
        Runtime.getRuntime().addShutdownHook(Thread { lock.close() })
        return lock
    }

    /** Restores and raises every visible top-level frame (the main window; hidden-to-tray stays hidden). */
    private fun bringToFront() {
        for (f in Frame.getFrames()) {
            if (!f.isVisible) continue
            if (f.extendedState and Frame.ICONIFIED != 0) f.extendedState = f.extendedState and Frame.ICONIFIED.inv()
            f.toFront()
            f.requestFocus()
        }
    }
}
