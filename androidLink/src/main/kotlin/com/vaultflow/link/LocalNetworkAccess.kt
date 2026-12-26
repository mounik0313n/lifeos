package com.vaultflow.link

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build

/**
 * Android 17+ (API 37) local network protection: LAN sockets and NSD need the runtime permission
 * `ACCESS_LOCAL_NETWORK`, which only LINK's own screen ([MainActivity]) can ask for (bug B1, 2026-12-26).
 */
object LocalNetworkAccess {
    const val PERMISSION = "android.permission.ACCESS_LOCAL_NETWORK"
    private const val API = 37

    fun required(): Boolean = Build.VERSION.SDK_INT >= API

    fun granted(context: Context): Boolean =
        !required() || context.checkSelfPermission(PERMISSION) == PackageManager.PERMISSION_GRANTED
}
