package com.vaultflow.core

import android.content.Context
import android.util.Log
import androidx.glance.GlanceId
import androidx.glance.action.ActionParameters
import androidx.glance.appwidget.action.ActionCallback
import com.vaultflow.shared.life.FoodCaptureIntent
import com.vaultflow.shared.life.LifeResult
import com.vaultflow.shared.store.PlanEditResult
import kotlinx.coroutines.withTimeoutOrNull

/** Widget action parameters (ids and numbers only; never text). */
internal object WidgetKeys {
    val ITEM_ID = ActionParameters.Key<String>("item_id")
    val MED_ID = ActionParameters.Key<String>("med_id")
    val SLOT_AT = ActionParameters.Key<Long>("slot_at")
    val HABIT_ID = ActionParameters.Key<String>("habit_id")
    val VALUE = ActionParameters.Key<Int>("value")
}

/**
 * Runs one widget tap through the SAME services the app uses, once the app's composition is initialised; then
 * refreshes the app state and every placed widget. Locked / not ready → nothing is written (logged as a code).
 * Undo stays in the app. Logs carry the action kind and a result code only.
 */
private suspend fun runTap(context: Context, kind: String, block: suspend (VaultFlowApplication, PhoneComposition) -> Boolean) {
    val app = context.applicationContext as VaultFlowApplication
    if (!app.ensureUnlockedInit()) {
        Log.i(TAG, "WIDGET_ACTION kind=$kind result=locked")
        return
    }
    val composition = withTimeoutOrNull(10_000L) { runCatching { app.awaitComposition() }.getOrNull() }
    if (composition == null) {
        Log.i(TAG, "WIDGET_ACTION kind=$kind result=not_ready")
        return
    }
    val ok = runCatching { block(app, composition) }.getOrElse { Log.w(TAG, "WIDGET_ACTION kind=$kind error=${it::class.simpleName}"); false }
    Log.i(TAG, "WIDGET_ACTION kind=$kind result=${if (ok) "ok" else "rejected"}")
    app.runtime.refreshState()
    WidgetRefresher.refreshAll(context)
}

private const val TAG = "VF_WIDGET"

private fun LifeResult.ok() = this is LifeResult.Ok
private fun PlanEditResult.ok() = this is PlanEditResult.Applied

/** Done → runtime.setTaskDone (TaskDone event; re-plans if a block is freed). */
class DoneAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        val itemId = parameters[WidgetKeys.ITEM_ID] ?: return
        runTap(context, "done") { app, _ -> app.runtime.setTaskDone(itemId, true).ok() }
    }
}

/** Snooze 10m → ReminderEngine.snooze10m on the item's latest active reminder (ReminderScheduled event). */
class SnoozeAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        val itemId = parameters[WidgetKeys.ITEM_ID] ?: return
        runTap(context, "snooze") { app, _ ->
            val ready = app.runtime.awaitReady()
            val reminderId = ready.database.vaultFlowQueries.selectActiveReminders().executeAsList()
                .filter { it.item_id == itemId }.maxByOrNull { it.fire_at }?.id ?: return@runTap false
            app.awaitReminderEngine().snooze10m(reminderId, System.currentTimeMillis())
            true
        }
    }
}

/** "+1 water" → LifeService.logFood(Water(1)) (undoable `food.logged`, same as "1 glass water" in capture). */
class WaterAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        runTap(context, "water") { _, c -> c.life?.service?.logFood(FoodCaptureIntent.Water(1))?.ok() == true }
    }
}

/** "Med taken" → LifeService.recordDose(med, slot, taken) for the due dose the widget showed (re-validated there). */
class MedTakenAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        val medId = parameters[WidgetKeys.MED_ID] ?: return
        val slotAt = parameters[WidgetKeys.SLOT_AT] ?: return
        runTap(context, "med") { _, c -> c.life?.service?.recordDose(medId, slotAt, taken = true)?.ok() == true }
    }
}

/** Energy 1–5 → runtime.logEnergy (energy check-in; a low value re-plans, as in Plan). */
class EnergyAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        val value = parameters[WidgetKeys.VALUE] ?: return
        runTap(context, "energy") { app, _ -> app.runtime.logEnergy(value).ok() }
    }
}

/** Habit check → runtime.setHabitDoneToday(habit, true) (habit check-in; frees its block, as in Goals). */
class HabitCheckAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        val habitId = parameters[WidgetKeys.HABIT_ID] ?: return
        runTap(context, "habit") { app, _ -> app.runtime.setHabitDoneToday(habitId, true).ok() }
    }
}
