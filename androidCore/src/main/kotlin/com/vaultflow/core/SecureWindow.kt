package com.vaultflow.core

import android.app.Activity
import android.content.pm.ApplicationInfo
import android.view.WindowManager

/**
 * §19 FLAG_SECURE. Owner decision (2026-12-26): skipped in DEBUG (debuggable) builds only, so the phone UI can be
 * screenshotted for device verification; release builds always set it. The check is the installed package's
 * FLAG_DEBUGGABLE (true only for debug builds), so no BuildConfig switch is needed.
 */
object SecureWindow {
    fun isDebugBuild(activity: Activity): Boolean = (activity.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0

    /** True when FLAG_SECURE was set (release); false on a debug build. */
    fun apply(activity: Activity): Boolean {
        if (isDebugBuild(activity)) return false
        activity.window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        return true
    }
}
