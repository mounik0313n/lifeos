package com.vaultflow.core

import com.vaultflow.shared.activity.ActivityService
import com.vaultflow.shared.engines.WorkAlignmentService
import com.vaultflow.shared.ui.ActivityController
import com.vaultflow.shared.ui.ExtraDestination
import com.vaultflow.shared.ui.RulesController
import com.vaultflow.shared.ui.WORK_SYNC_PHONE_ID
import com.vaultflow.shared.ui.activityDestination
import com.vaultflow.shared.ui.rulesDestination
import com.vaultflow.shared.ui.workSyncDestination
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Phone More → Work, Rules and Activity (shared screens; same engines as Desk). Kept out of MainActivity so the
 * Activity stays thin: Work reads the laptop's synced activity next to today's plan, Rules run on the phone's
 * RulesEngine (device "phone"), Activity reads the event log + this device's rule firings.
 */
internal object PhoneMoreScreens {
    fun destinations(app: VaultFlowApplication, scope: CoroutineScope, composition: () -> PhoneComposition?): List<ExtraDestination> {
        val runtime = app.runtime
        var align: WorkAlignmentService? = null
        val work = workSyncDestination(WORK_SYNC_PHONE_ID, null) {
            align ?: composition()?.life?.let { h -> WorkAlignmentService(h.database, h.eventStore, System::currentTimeMillis).also { align = it } }
        }
        val rules = RulesController(scope, runtime::awaitReady, { runCatching { app.awaitComposition() }.getOrNull()?.rules }, System::currentTimeMillis, "phone") {
            runtime.refreshState()
            scope.launch(Dispatchers.IO) { runCatching { composition()?.rearmRuleAlarm() } } // a new / edited time rule arms its wake-up
        }
        var activity: ActivityService? = null
        val activityUi = ActivityController(scope, {
            activity ?: runtime.awaitReady().let { r ->
                ActivityService(r.database, r.eventStore, System::currentTimeMillis, "phone") { composition()?.rules?.views().orEmpty() }
            }.also { activity = it }
        }) { runtime.refreshState() }
        return listOf(work, rulesDestination(rules), activityDestination(activityUi))
    }
}
