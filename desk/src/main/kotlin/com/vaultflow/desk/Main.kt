package com.vaultflow.desk

import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import com.vaultflow.shared.ui.NowScreen

fun main() = application {
    Window(
        onCloseRequest = ::exitApplication,
        title = "VaultFlow Desk",
    ) {
        NowScreen(appLabel = "DESK")
    }
}
