package com.vaultflow.core

import android.Manifest
import android.content.Intent
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.health.connect.client.PermissionController
import androidx.lifecycle.lifecycleScope
import com.vaultflow.shared.connectors.ConnectorIds
import com.vaultflow.shared.ui.ConnectorsIntent
import kotlinx.coroutines.launch

/**
 * Settings → Connectors on Android: runtime permissions (calendar, call log), the Health Connect permission
 * contract, and the system Usage-access screen (special access; no runtime dialog exists). Must be
 * constructed before the activity is STARTED (it registers activity-result launchers).
 */
class ConnectorPermissions(private val activity: ComponentActivity, private val hub: () -> ConnectorHub) {
    private val calendarLauncher =
        activity.registerForActivityResult(ActivityResultContracts.RequestPermission()) { refreshAndPull(ConnectorIds.CALENDAR) }
    private val callLogLauncher =
        activity.registerForActivityResult(ActivityResultContracts.RequestPermission()) { refreshAndPull(ConnectorIds.CALL_LOG) }
    private val healthLauncher =
        activity.registerForActivityResult(PermissionController.createRequestPermissionResultContract()) { refreshAndPull(ConnectorIds.HEALTH) }

    fun handle(intent: ConnectorsIntent) {
        when (intent) {
            is ConnectorsIntent.SetEnabled -> hub().setEnabled(intent.connectorId, intent.enabled)
            ConnectorsIntent.PullNow -> activity.lifecycleScope.launch {
                hub().pull(listOf(ConnectorIds.CALENDAR, ConnectorIds.HEALTH, ConnectorIds.USAGE, ConnectorIds.CALL_LOG))
            }
            is ConnectorsIntent.Grant -> when (intent.connectorId) {
                ConnectorIds.CALENDAR -> calendarLauncher.launch(Manifest.permission.READ_CALENDAR)
                ConnectorIds.HEALTH -> if (hub().health.available()) healthLauncher.launch(HealthConnectConnector.PERMISSIONS)
                ConnectorIds.USAGE -> openUsageAccess()
                ConnectorIds.CALL_LOG -> callLogLauncher.launch(Manifest.permission.READ_CALL_LOG)
            }
        }
    }

    /** Re-check after the user returns from the Usage-access screen. */
    fun onResume() = activity.lifecycleScope.launch { hub().refreshUi() }

    private fun refreshAndPull(id: String) {
        activity.lifecycleScope.launch { hub().pull(listOf(id)) }
    }

    private fun openUsageAccess() {
        val intent = Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { activity.startActivity(intent) }
    }
}
