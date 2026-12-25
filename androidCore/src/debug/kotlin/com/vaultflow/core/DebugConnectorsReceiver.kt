package com.vaultflow.core

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.vaultflow.shared.connectors.ConnectorIds
import com.vaultflow.shared.store.DayPlanService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Debug-only (DUMP-protected) harness hook for `scripts/phone-test.ps1` CONNECTORS: pulls every connector,
 * re-plans, then logs content-free numbers only (counts, overlaps; never titles).
 */
class DebugConnectorsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_PULL) return
        val app = context.applicationContext as VaultFlowApplication
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                if (!app.ensureUnlockedInit()) { Log.w(TAG, "CONNECTORS=SKIPPED_LOCKED"); return@launch }
                val res = app.connectorHub.pull(listOf(ConnectorIds.CALENDAR, ConnectorIds.HEALTH, ConnectorIds.USAGE))
                res.forEach { (id, r) -> Log.i(TAG, "CONNECTOR id=$id $r") }
                app.connectorHub.refreshUi()
                Log.i(TAG, "CONNECTOR_PERM calendar=${app.connectorHub.calendar.hasPermission()} usage=${app.connectorHub.usage.hasAccess()}")
                app.runtime.replanToday(DayPlanService.TRIGGER_MANUAL)
                val plan = app.runtime.uiState.value.plan
                val overlaps = plan.blocks.count { b -> plan.fixedEvents.any { f -> b.startAt < f.endAt && f.startAt < b.endAt } }
                Log.i(TAG, "PLAN_FIXED fixed=${plan.fixedEvents.size} blocks=${plan.blocks.size} overlaps=$overlaps")
                app.runtime.uiState.value.connectors.rows.forEach { Log.i(TAG, "CONNECTOR_ROW id=${it.id} state=${it.state} enabled=${it.enabled}") }
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        const val TAG = "VF_DEBUG"
        const val ACTION_PULL = "com.vaultflow.core.debug.CONNECTORS_PULL"
    }
}
