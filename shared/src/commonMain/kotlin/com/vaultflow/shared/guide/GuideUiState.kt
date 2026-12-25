package com.vaultflow.shared.guide

/** What Now shows for the guide (built by [GuideService.uiState] on every runtime refresh). */
data class GuideUiState(
    val primary: GuideAction? = null,
    val alternatives: List<GuideAction> = emptyList(),
    /** "I'm stuck" open → the 3-step mini plan for the next hour. */
    val stuckOpen: Boolean = false,
    val stuck: List<StuckStep> = emptyList(),
    val overload: OverloadReport? = null,
    val fixRunId: String? = null,
    val fixPending: Int = 0,
    val cards: List<GuideService.RoutineCardRow> = emptyList(),
    /** Close-the-day card: open after (shutdown − 30 min) or when the owner taps "Close the day". */
    val closeDayOpen: Boolean = false,
    val closeDay: GuideService.CloseDay? = null,
    val tomorrowDay: String = "",
    val workLife: WorkLifeScoreView? = null,
    val settings: GuideSettings = GuideSettings(),
    val message: String? = null,
    val undoSagaId: String? = null,
)

/** Builds the UI state; [prev] carries the owner's open / message / undo state across refreshes. */
fun GuideService.uiState(nowMs: Long, prev: GuideUiState): GuideUiState {
    val s = snapshot(nowMs)
    val ranking = NextBestAction.rank(s)
    val span = (s.shutdownMs - s.dayStartMs).coerceAtLeast(1L)
    val closeAuto = nowMs >= s.shutdownMs - 30 * 60_000L
    // A tapped "Close the day" stays open for the rest of the afternoon/evening, never into the next morning.
    val closeOpen = closeAuto || (prev.closeDayOpen && com.vaultflow.shared.model.IstTime.toLocalDateTime(nowMs).hour >= 12)
    val tomorrow = com.vaultflow.shared.model.IstTime.toLocalDateTime(nowMs + 86_400_000L).date.toString()
    return prev.copy(
        primary = ranking.primary,
        alternatives = ranking.alternatives,
        stuck = if (prev.stuckOpen) StuckPlan.build(s, ranking) else emptyList(),
        overload = OverloadDetector.detect(s),
        fixRunId = fixRunId(nowMs),
        fixPending = pendingFix(nowMs),
        cards = routineCards(nowMs),
        closeDayOpen = closeOpen,
        closeDay = if (closeOpen) closeDay(nowMs) else null,
        tomorrowDay = tomorrow,
        workLife = WorkLifeScore.compute(com.vaultflow.shared.store.DayPlanService.istDay(nowMs), s.wellbeing, s.settings, (nowMs - s.dayStartMs).toDouble() / span),
        settings = s.settings,
    )
}
