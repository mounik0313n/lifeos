package com.vaultflow.shared.patterns

import com.vaultflow.shared.events.HabitSnapshot
import com.vaultflow.shared.guide.GuideKind
import com.vaultflow.shared.guide.GuidePatternHint
import com.vaultflow.shared.life.CoachEngine
import com.vaultflow.shared.life.LifeResult
import com.vaultflow.shared.life.LifeService
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.store.AppendOutcome
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.GoalsCommand
import com.vaultflow.shared.store.LifeCommand
import com.vaultflow.shared.store.VaultFlowDatabase
import com.vaultflow.shared.ui.i18n.S
import com.vaultflow.shared.ui.i18n.UiLang
import com.vaultflow.shared.ui.i18n.VfStrings
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.minus

/** What the Dashboard "Patterns" section shows. [learning] = fewer than 14 days with data so far. */
data class PatternsUi(
    val dataDays: Int,
    val minDays: Int,
    val learning: Boolean,
    val insights: List<Insight>,
)

/**
 * Composition-root glue for the [PatternsEngine] (lives in [com.vaultflow.shared.life.LifeHub], so the phone and Desk
 * both reach it): feature rows ([PatternFeatureReader]) → engine → hidden insights filtered out → UI / Guide.
 * Writes only through EXISTING commands: Hide = `coach.card.dismissed` for `pattern:<id>` (the card-dismiss path),
 * accept = `habit.created` (GoalsCommand.CreateHabit) or `slot.template.added` (LifeService), both Undoable.
 * The engine's report is cached per IST day (the window ends yesterday) and dropped after any write here.
 */
class PatternsService(
    private val database: VaultFlowDatabase,
    private val eventStore: EventStore,
    coach: CoachEngine,
    private val clockNowMs: () -> Long,
    private val life: LifeService? = null,
) {
    private val reader = PatternFeatureReader(database, coach)
    private var cache: Pair<String, PatternReport>? = null

    /** Rows for the window ending yesterday (today is still incomplete). */
    fun rows(nowMs: Long = clockNowMs()): List<DayFeatures> {
        val yesterday = IstTime.toLocalDateTime(nowMs).date.minus(DatePeriod(days = 1))
        return reader.range(yesterday, PatternsEngine.WINDOW_DAYS, nowMs)
    }

    fun report(nowMs: Long = clockNowMs()): PatternReport {
        // Starter pack (2026-12-26): no statistics over made-up days; patterns pause while starter rows are live.
        if (com.vaultflow.shared.datatools.DataToolsService.starterLive(database)) return PatternsEngine.analyze(emptyList())
        val key = IstTime.toLocalDateTime(nowMs).date.toString()
        cache?.takeIf { it.first == key }?.let { return it.second }
        return PatternsEngine.analyze(rows(nowMs)).also { cache = key to it }
    }

    fun ui(lang: UiLang = UiLang.EN, nowMs: Long = clockNowMs(), max: Int = MAX_SHOWN): PatternsUi {
        val r = report(nowMs)
        val shown = r.findings.filterNot { isHidden(it.id) }.take(max).map { it.render(lang) }
        return PatternsUi(r.dataDays, PatternsEngine.MIN_DAYS, r.learning, shown)
    }

    /** The top visible insight, for the Guide's why-line. */
    fun top(nowMs: Long = clockNowMs()): PatternFinding? = report(nowMs).findings.firstOrNull { !isHidden(it.id) }

    /**
     * The Guide's why-hint from the top visible insight, only when it fits the moment: the deep-work peak while inside
     * that window, late screens → sleep after 21:00, steps → mood for a break. Anything else: no hint (keep it light).
     */
    fun guideHint(nowMs: Long = clockNowMs()): GuidePatternHint? {
        val f = top(nowMs) ?: return null
        val hour = IstTime.toLocalDateTime(nowMs).hour
        fun hint(kinds: Set<GuideKind>, why: S) = GuidePatternHint(f.id, kinds, VfStrings.get(why, UiLang.EN))
        return when (f.id) {
            "deep_peak" -> {
                val start = f.args.firstOrNull()?.substringBefore(':')?.toIntOrNull() ?: return null
                if (hour in start until start + 2) hint(setOf(GuideKind.TASK, GuideKind.BLOCK, GuideKind.SLOT), S.PAT_WHY_PEAK) else null
            }
            "sleep_late_screen" -> if (hour >= 21) hint(setOf(GuideKind.SCREEN, GuideKind.SHUTDOWN, GuideKind.REST), S.PAT_WHY_LATE_SCREEN) else null
            "mood_steps" -> hint(setOf(GuideKind.BREAK), S.PAT_WHY_MOVE)
            else -> null
        }
    }

    fun isHidden(insightId: String): Boolean = database.lifeQueries.selectCardById(cardId(insightId)).executeAsOneOrNull()?.dismissed == 1L

    /** "Hide this insight": the existing card-dismiss event on `pattern:<id>`. */
    suspend fun hide(insightId: String): LifeResult {
        if (insightId !in PatternsEngine.TEST_IDS) return LifeResult.Rejected("unknown_insight")
        val outs = eventStore.append(listOf(LifeCommand.DismissCard(cardId(insightId))), Actor.USER)
        return outcome(outs, cardId(insightId))
    }

    /** Accepts the suggested if-then plan of [insightId]: one habit or one ideal-week slot. */
    suspend fun accept(insightId: String, lang: UiLang = UiLang.EN, nowMs: Long = clockNowMs()): LifeResult {
        val f = report(nowMs).findings.firstOrNull { it.id == insightId && !isHidden(it.id) } ?: return LifeResult.Rejected("no_such_insight")
        val spec = f.action ?: return LifeResult.Rejected("no_suggestion")
        cache = null
        return when (spec) {
            is PatternActionSpec.Habit -> {
                val title = VfStrings.get(spec.title, lang)
                val exists = database.goalsQueries.selectVisibleHabits().executeAsList().any { it.status == "active" && it.title.equals(title, ignoreCase = true) }
                if (exists) return LifeResult.Rejected("already_added")
                val id = Id.uuidv7(nowMs)
                val outs = eventStore.append(listOf(GoalsCommand.CreateHabit(id, HabitSnapshot(title, spec.schedule, "", spec.durationMin))), Actor.USER)
                outcome(outs, id.value)
            }
            is PatternActionSpec.Slot -> life?.addSlotTemplate(spec.draft) ?: LifeResult.Rejected("no_life_service")
        }
    }

    private fun outcome(outs: List<AppendOutcome>, id: String): LifeResult {
        if (outs.any { it !is AppendOutcome.Applied }) return LifeResult.Rejected("refused")
        cache = null
        return LifeResult.Ok(id, outs.map { (it as AppendOutcome.Applied).event.id.value })
    }

    companion object {
        const val MAX_SHOWN = 3
        const val CARD_PREFIX = "pattern:"

        fun cardId(insightId: String) = CARD_PREFIX + insightId

        /** Short confirmations for the UI. */
        fun message(r: LifeResult, okKey: S, lang: UiLang): String = when (r) {
            is LifeResult.Ok -> VfStrings.get(okKey, lang)
            is LifeResult.Rejected -> if (r.reason == "already_added") VfStrings.get(S.PAT_ALREADY, lang) else VfStrings.get(S.PAT_NOT_SAVED, lang, r.reason.replace('_', ' '))
        }
    }
}
