package com.vaultflow.shared.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.staticCompositionLocalOf
import com.vaultflow.shared.ui.widget.WidgetSnapshot

/** The Desk "Today" strip's data (the same [WidgetSnapshot] the phone widgets render); null = no strip. */
val LocalTodaySummary = staticCompositionLocalOf<WidgetSnapshot?> { null }

/** The four strip cards as plain text (pure; also what the selftest checks). */
data class TodayCard(val label: String, val value: String, val caption: String?, val alert: Boolean = false)

internal fun todayCards(s: WidgetSnapshot): List<TodayCard> = listOf(
    TodayCard("Plan", if (s.totalToday == 0) "Nothing yet" else "${s.doneToday}/${s.totalToday} done", s.freeMinutesLeft.takeIf { it > 0 }?.let { WidgetSnapshot.hm(it) + " free" }),
    TodayCard("Next", s.headline, s.headlineDetail),
    TodayCard(
        "Meds · water",
        s.meds?.label ?: "No meds",
        s.water?.let { "Water ${it.label} " + if (it.target == null && it.glasses == 1) "glass" else "glasses" },
        alert = s.meds?.late == true,
    ),
    TodayCard("Focus", s.focusMin?.let { WidgetSnapshot.hm(it) } ?: "–", "on this laptop today"),
)

/**
 * The home cards' life numbers ([WidgetSnapshot] with water, meds, steps, step goal and WorkSensor focus), rebuilt
 * when tasks / plan / habits change and every 30 s. [life] reads the life read models (null = not ready → no life
 * numbers); Desk and phone use the same builder the widgets use.
 */
@Composable
fun rememberTodaySummary(state: VaultFlowUiState, clockNowMs: () -> Long, life: () -> com.vaultflow.shared.life.LifeHub?): WidgetSnapshot? {
    val latest by androidx.compose.runtime.rememberUpdatedState(state)
    val summary by androidx.compose.runtime.produceState<WidgetSnapshot?>(null, state.nowItems, state.plan, state.goals.habits, state.dbReady) {
        while (true) {
            value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                runCatching {
                    val now = clockNowMs()
                    val lifeData = life()?.let { com.vaultflow.shared.life.WidgetLifeReader.read(it, now) }
                    com.vaultflow.shared.ui.widget.WidgetSnapshotBuilder.build(latest, lifeData, now)
                }.getOrNull()
            }
            kotlinx.coroutines.delay(30_000L)
        }
    }
    return summary
}
