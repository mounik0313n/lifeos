package com.vaultflow.shared.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import com.vaultflow.shared.life.LifeHub
import com.vaultflow.shared.life.LifeResult
import com.vaultflow.shared.life.LifeScreenModel
import com.vaultflow.shared.ui.kit.NavItem
import com.vaultflow.shared.ui.theme.VfIcons
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Life screen destination (owner decision 2026-12-25), shared by Desk (sidebar) and phone ("More" sheet).
 * [hub] is read lazily: the composition root builds the [LifeHub] after the DB opens.
 */
fun lifeDestination(id: String, group: String?, hub: () -> LifeHub?): ExtraDestination = ExtraDestination(
    nav = NavItem(id, "Life", VfIcons.Target, group = group),
    title = "Life",
    subtitle = "Health · Meds · Fitness · Work · Skills · Wellbeing: today and the last 7 days",
) { LifeScreenHost(hub) }

/** The model comes from [LifeHub.dashboard] (read models only); every action is a LifeService append. */
@Composable
fun LifeScreenHost(hub: () -> LifeHub?) {
    val scope = rememberCoroutineScope()
    var model by remember { mutableStateOf<LifeScreenModel?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var version by remember { mutableStateOf(0) }
    LaunchedEffect(version) {
        while (true) {
            val h = hub()
            if (h != null) model = withContext(Dispatchers.Default) { runCatching { h.dashboard.build() }.getOrNull() } ?: model
            delay(60_000L)
        }
    }
    fun act(block: suspend (LifeHub) -> String?) {
        val h = hub()
        if (h == null) { message = "Starting…"; return }
        scope.launch {
            message = withContext(Dispatchers.Default) { runCatching { block(h) }.getOrElse { "Failed: ${it::class.simpleName}" } }
            version++
        }
    }
    fun say(r: LifeResult, ok: String) = when (r) {
        is LifeResult.Ok -> ok
        is LifeResult.Rejected -> "Not saved: ${r.reason.replace('_', ' ')}"
    }
    LifeTab(
        model = model,
        message = message,
        actions = LifeActions(
            quickLog = { t -> act { it.handleCapture(t) ?: "Not a life log. Use capture for tasks." } },
            dose = { id, slot, taken -> act { say(it.service.recordDose(id, slot, taken), if (taken) "Marked taken." else "Marked skipped.") } },
            addMedication = { input -> act { say(it.service.addMedication(input), "Added. Reminders set on the phone.") } },
            stopMedication = { id -> act { say(it.service.stopMedication(id), "Stopped. Reminders cancelled.") } },
            dismissCard = { id -> act { say(it.service.dismissCard(id), "Dismissed.") } },
            setLimit = { cat, min -> act { say(it.service.setLimit(cat, min), if (min == null) "Limit removed." else "Limit set.") } },
        ),
    )
}
