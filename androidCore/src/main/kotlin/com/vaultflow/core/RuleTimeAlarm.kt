package com.vaultflow.core

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.UserManager
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Owner decision (2026-12-26): owner time rules fire on time, not on the next 15-min Guardian tick. One wake-up alarm
 * at `RulesEngine.nextTimeTriggerAt()` (exact while idle when allowed, else the inexact while-idle fallback), re-armed
 * after every evaluation, rule change, app start / boot and periodic tick. The same request code + FLAG_UPDATE_CURRENT
 * makes re-arming idempotent (one pending alarm at most). Budget, quiet hours and cooldowns are the engine's own.
 * Logs ids and times only.
 */
object RuleTimeAlarm {
    private const val TAG = "VF_RULES"
    private const val REQUEST_CODE = 0x52544D // "RTM"
    const val ACTION_TICK = "com.vaultflow.core.action.RULE_TIME_TICK"

    // USE_EXACT_ALARM is declared in AndroidManifest.xml; canScheduleExactAlarms() is checked first.
    @SuppressLint("MissingPermission")
    fun arm(context: Context, atMs: Long?) {
        val am = context.getSystemService(AlarmManager::class.java) ?: return
        val pi = pendingIntent(context)
        if (atMs == null) {
            am.cancel(pi)
            Log.i(TAG, "RULE_ALARM=none")
            return
        }
        val exact = am.canScheduleExactAlarms()
        if (exact) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMs, pi) else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMs, pi)
        Log.i(TAG, "RULE_ALARM at=$atMs exact=$exact")
    }

    private fun pendingIntent(context: Context): PendingIntent = PendingIntent.getBroadcast(
        context, REQUEST_CODE,
        Intent(context, RuleTimeReceiver::class.java).setAction(ACTION_TICK),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
}

/** Not exported: fired only by [RuleTimeAlarm]'s own immutable PendingIntent. Evaluates time rules, then re-arms. */
class RuleTimeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != RuleTimeAlarm.ACTION_TICK) return
        val um = context.getSystemService(Context.USER_SERVICE) as UserManager
        if (!um.isUserUnlocked) return // SystemEventsReceiver (USER_UNLOCKED) starts the app, which re-arms
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val app = context.applicationContext as VaultFlowApplication
                if (app.ensureUnlockedInit()) {
                    withTimeoutOrNull(BUDGET_MS) { app.awaitComposition().ruleTimeTick() }
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                Log.w("VF_RULES", "RULE_TICK=FAIL reason=${e::class.simpleName}")
            } finally {
                pending.finish()
            }
        }
    }

    private companion object {
        const val BUDGET_MS = 8_000L
    }
}
