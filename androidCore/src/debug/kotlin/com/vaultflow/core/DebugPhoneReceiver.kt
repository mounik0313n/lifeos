package com.vaultflow.core

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Base64
import android.util.Log
import com.vaultflow.shared.connectors.ConnectorIds
import com.vaultflow.shared.connectors.RawNotification
import com.vaultflow.shared.guardian.RegexInitCheck
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

/**
 * DEBUG-ONLY harness hooks for `scripts/phone-test.ps1` (phone completion). Protected by
 * `android.permission.DUMP` (adb shell only); lives in `src/debug`, so release never has it.
 * Logs ONLY node ids, counts, result kinds and error classes: never codes, PSKs, keys or notification text.
 *
 *   SYNC_PAIR --es code_b64 <Base64(Desk pairing JSON)>   VF_SYNC SYNC_PAIR=PASS|FAIL
 *   SYNC_PAIR_SAS --es addr <ip:port>                     VF_SYNC SAS_SHOWN digits_len=6 (never the digits), then SYNC_PAIR_SAS=PASS|FAIL
 *   SYNC_PAIR_CONFIRM [--ez match false]                  VF_SYNC SYNC_PAIR_CONFIRM=<delivered> (taps Match / Don't match)
 *   SYNC_NOW / SYNC_STATUS / SYNC_UNPAIR_ALL              VF_SYNC ...
 *   UPI_INJECT --es pkg <pkg> --es title <t> --es text <x>  VF_CONNECTOR UPI_INJECT result=<kind> (synthetic text only)
 *   CONNECTOR_STATUS                                       VF_CONNECTOR counters + ledger/signal counts
 *   GUARDIAN_RUN                                           VF_GUARDIAN GUARDIAN_CYCLE ...
 *   KEY_STATUS                                             VF_SECURITY KEY_STATUS ...
 *   MODEL_STATUS                                           VF_BRAIN MODEL_STATUS model=<id> state=<MISSING|VERIFIED|UNPINNED> ...
 *   NUDGE_STOP --es rule <ruleId>                          VF_RULES NUDGE_STOP_CHECK muted=<bool> restored=<bool> (real stop path, then undone)
 *   REGEX_CHECK                                            VF_DEBUG REGEX_CHECK ok=<n> failed=<object names|-> (ICU init of every Regex holder)
 *   ENGINE_STATUS                                          VF_APP ENGINE_STATUS <id>=<OK|FAILED(<Class>)|SKIPPED> ... (phone engines + runtime services)
 */
class DebugPhoneReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as VaultFlowApplication
        val action = intent.action?.substringAfterLast('.') ?: return
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                if (!app.ensureUnlockedInit()) {
                    logBoth(action, "$action=SKIPPED_LOCKED")
                    return@launch
                }
                // These two need no composition: answer before awaiting it, so they still report on a stuck start.
                if (action == "KEY_STATUS") {
                    Log.i(TAG_SEC, "KEY_STATUS ${app.keyStatusLine()}")
                    return@launch
                }
                if (action == "MODEL_STATUS") {
                    Log.i("VF_BRAIN", "MODEL_STATUS ${app.phoneBrain.statusLine()}")
                    return@launch
                }
                if (action == "REGEX_CHECK") { // needs no composition: it is the thing that can kill it
                    Log.i("VF_DEBUG", "REGEX_CHECK ${RegexInitCheck.run().logLine()}")
                    return@launch
                }
                val c = withTimeout(20_000) { app.awaitComposition() }
                when (action) {
                    "SYNC_PAIR" -> {
                        val code = intent.getStringExtra("code_b64")?.let { runCatching { String(Base64.decode(it, Base64.DEFAULT), Charsets.UTF_8) }.getOrNull() }
                        if (code == null) {
                            Log.i(TAG_SYNC, "SYNC_PAIR=FAIL reason=missing_or_bad_code_b64")
                        } else {
                            val r = c.sync.pairWithCode(code)
                            Log.i(TAG_SYNC, if (r.isSuccess) "SYNC_PAIR=PASS peer=${r.getOrNull()}" else "SYNC_PAIR=FAIL reason=${r.exceptionOrNull()?.let { it::class.simpleName }}")
                        }
                    }
                    "SYNC_PAIR_SAS" -> {
                        val addr = intent.getStringExtra("addr").orEmpty()
                        // The pairing outlives this broadcast (it waits up to 2 min for SYNC_PAIR_CONFIRM): own scope.
                        CoroutineScope(Dispatchers.IO).launch {
                            val r = c.sync.pairWithAddress(addr) { n -> Log.i(TAG_SYNC, "SAS_SHOWN digits_len=$n") }
                            Log.i(TAG_SYNC, if (r.isSuccess) "SYNC_PAIR_SAS=PASS peer=${r.getOrNull()}" else "SYNC_PAIR_SAS=FAIL reason=${r.exceptionOrNull()?.let { (it as? com.vaultflow.shared.sync.SasPairingException)?.code ?: it::class.simpleName }}")
                        }
                        Log.i(TAG_SYNC, "SYNC_PAIR_SAS=STARTED")
                    }
                    "SYNC_PAIR_CONFIRM" -> {
                        val match = intent.getBooleanExtra("match", true)
                        Log.i(TAG_SYNC, "SYNC_PAIR_CONFIRM=${c.sync.confirmSas(match)} match=$match")
                    }
                    "SYNC_NOW" -> {
                        val rep = c.sync.syncNow("debug")
                        val err = rep.note ?: rep.sessions.firstNotNullOfOrNull { it.error }
                        Log.i(TAG_SYNC, "SYNC_NOW=${if (rep.ok) "PASS" else "FAIL"} sessions=${rep.sessions.size} sent=${rep.sessions.sumOf { it.sent }} received=${rep.sessions.sumOf { it.received }} err=${err?.substringBefore(':') ?: "-"}")
                    }
                    "SYNC_STATUS" -> {
                        c.sync.start()
                        Log.i(TAG_SYNC, "SYNC_STATUS ${c.sync.statusLine()} link=${c.pipes.linkInstalled()}")
                    }
                    "SYNC_UNPAIR_ALL" -> {
                        c.sync.start()
                        c.sync.unpairAll()
                        Log.i(TAG_SYNC, "SYNC_UNPAIR_ALL=PASS ${c.sync.statusLine()}")
                    }
                    "UPI_INJECT" -> {
                        val raw = RawNotification(
                            pkg = intent.getStringExtra("pkg").orEmpty(),
                            title = intent.getStringExtra("title"),
                            text = intent.getStringExtra("text"),
                            postedAt = System.currentTimeMillis(),
                            key = "debug-" + System.nanoTime(),
                        )
                        val r = checkNotNull(c.connectors) { "connectors engine down" }.onNotification(raw)
                        Log.i(TAG_CONN, "UPI_INJECT result=${r::class.simpleName}")
                    }
                    "CONNECTOR_STATUS" -> {
                        val n = checkNotNull(c.connectors) { "connectors engine down" }.counters(ConnectorIds.NOTIFICATIONS)
                        val db = c.runtime.awaitReady().database
                        val upi = db.connectorsQueries.countSignalsOfKind("money.upi").executeAsOne()
                        val ledger = db.connectorsQueries.sumLedgerBetween("debit", 0L, Long.MAX_VALUE).executeAsOne().n
                        Log.i(TAG_CONN, "CONNECTOR_STATUS recorded=${n.recorded} droppedSensitive=${n.droppedSensitive} ignoredPackage=${n.ignoredPackage} notTransaction=${n.notTransaction} upiSignals=$upi ledgerDebits=$ledger")
                    }
                    "GUARDIAN_RUN" -> GuardianWorker.logReport(c.periodic("debug"))
                    "NUDGE_STOP" -> {
                        val rule = intent.getStringExtra("rule").orEmpty()
                        val rules = checkNotNull(c.rules) { "rules engine down" } // FAIL reason=IllegalStateException
                        val wasMuted = rules.isMuted(rule)
                        val muted = NudgeActionReceiver.stopSuggesting(app, rule, notificationId = null)
                        if (!wasMuted) rules.unmute(rule) // leave the owner's settings as they were
                        Log.i("VF_RULES", "NUDGE_STOP_CHECK muted=$muted restored=${!wasMuted && !rules.isMuted(rule)}")
                    }
                    "ENGINE_STATUS" -> Log.i("VF_APP", "ENGINE_STATUS ${c.engines.stateCodes()} ${c.runtime.services.stateCodes()}")
                }
            } catch (e: Exception) {
                // Class names only; the cause shows why the composition never came up (e.g. DbOpenFailedException).
                logBoth(action, "$action=FAIL reason=${e::class.simpleName}${e.cause?.let { " cause=${it::class.simpleName}" }.orEmpty()}")
            } finally {
                pending.finish()
            }
        }
    }

    /** Every failure goes to VF_SYNC (the script's catch-all) AND to the action's own tag. */
    private fun logBoth(action: String, line: String) {
        Log.w(TAG_SYNC, line)
        val own = TAG_BY_ACTION[action]
        if (own != null && own != TAG_SYNC) Log.w(own, line)
    }

    private companion object {
        val TAG_BY_ACTION = mapOf(
            "UPI_INJECT" to "VF_CONNECTOR", "CONNECTOR_STATUS" to "VF_CONNECTOR", "GUARDIAN_RUN" to "VF_GUARDIAN",
            "KEY_STATUS" to "VF_SECURITY", "MODEL_STATUS" to "VF_BRAIN", "NUDGE_STOP" to "VF_RULES",
            "REGEX_CHECK" to "VF_DEBUG", "ENGINE_STATUS" to "VF_APP",
        )
        const val TAG_SYNC = "VF_SYNC"
        const val TAG_CONN = "VF_CONNECTOR"
        const val TAG_SEC = "VF_SECURITY"
    }
}
