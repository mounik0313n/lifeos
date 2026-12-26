package com.vaultflow.shared.rules

import com.vaultflow.shared.events.RuleSpec
import com.vaultflow.shared.ui.i18n.S
import com.vaultflow.shared.ui.i18n.UiLang
import com.vaultflow.shared.ui.i18n.VfStrings

/** Plain-words labels for the rule builder and the rule list (EN / TE / HI via VfStrings). Pure, unit-tested. */
object RuleWords {
    /** Day presets in the builder: (ISO weekdays, label). Empty = every day. */
    val DAY_PRESETS: List<Pair<List<Int>, S>> = listOf(
        emptyList<Int>() to S.RULE_D_EVERY,
        listOf(1, 2, 3, 4, 5) to S.RULE_D_WEEKDAYS,
        listOf(6, 7) to S.RULE_D_WEEKEND,
    )

    /** Time-window presets for signal rules: (fromMin, toMin, label); null/null = any time. */
    val WINDOW_PRESETS: List<Triple<Int?, Int?, S>> = listOf(
        Triple(null, null, S.RULE_WIN_ANY),
        Triple(6 * 60, 12 * 60, S.RULE_WIN_MORNING),
        Triple(9 * 60, 18 * 60, S.RULE_WIN_DAY),
        Triple(17 * 60, 22 * 60, S.RULE_WIN_EVENING),
    )

    val COOLDOWNS: List<Pair<Int, S>> = listOf(30 to S.RULE_C_30, 60 to S.RULE_C_1H, 180 to S.RULE_C_3H, 24 * 60 to S.RULE_C_DAY, 7 * 24 * 60 to S.RULE_C_WEEK)

    /** Builder "When" choices in order. */
    val WHEN_KINDS: List<String> = listOf(UserRuleCompiler.WHEN_TIME) + RuleSignal.entries.map { it.id }

    fun whenLabel(kind: String, lang: UiLang): String = VfStrings.get(
        when (RuleSignal.of(kind)) {
            null -> S.RULE_W_TIME
            RuleSignal.TASK_OVERDUE -> S.RULE_W_TASK_OVERDUE
            RuleSignal.HABIT_MISSED -> S.RULE_W_HABIT_MISSED
            RuleSignal.FOCUS_LONG -> S.RULE_W_FOCUS_LONG
            RuleSignal.SLEEP_SHORT -> S.RULE_W_SLEEP_SHORT
            RuleSignal.LOW_ENERGY -> S.RULE_W_LOW_ENERGY
            RuleSignal.LAPTOP_DRIFT -> S.RULE_W_LAPTOP_DRIFT
            RuleSignal.SCREEN_TIME -> S.RULE_W_SCREEN_TIME
        },
        lang,
    )

    fun thresholdLabel(signal: RuleSignal, n: Int, lang: UiLang): String = VfStrings.get(
        when (signal.unit) {
            RuleSignal.Measure.COUNT -> S.RULE_T_COUNT
            RuleSignal.Measure.MINUTES -> S.RULE_T_MIN
            RuleSignal.Measure.HOURS -> S.RULE_T_HOURS
            RuleSignal.Measure.LEVEL -> S.RULE_T_LEVEL
        },
        lang, n,
    )

    /** Step for the − / + threshold buttons. */
    fun thresholdStep(signal: RuleSignal): Int = when (signal.unit) {
        RuleSignal.Measure.MINUTES -> if (signal.max > 300) 15 else 5
        else -> 1
    }

    fun actionLabel(action: String, lang: UiLang): String = VfStrings.get(
        when (action) {
            RuleActions.TASK -> S.RULE_A_TASK
            RuleActions.HABIT -> S.RULE_A_HABIT
            RuleActions.NUDGE -> S.RULE_A_NUDGE
            else -> S.RULE_A_REMIND
        },
        lang,
    )

    fun textLabel(action: String, lang: UiLang): String = VfStrings.get(
        when (action) {
            RuleActions.TASK -> S.RULE_TEXT_TASK
            RuleActions.HABIT -> S.RULE_TEXT_HABIT
            else -> S.RULE_TEXT_REMIND
        },
        lang,
    )

    fun cooldownLabel(min: Int, lang: UiLang): String =
        (COOLDOWNS.firstOrNull { it.first == min }?.second ?: COOLDOWNS.minByOrNull { kotlin.math.abs(it.first - min) }!!.second).let { VfStrings.get(it, lang) }

    fun daysLabel(days: List<Int>, lang: UiLang): String {
        val d = days.distinct().sorted()
        DAY_PRESETS.firstOrNull { it.first == d || (d.isEmpty() && it.first.isEmpty()) }?.let { return VfStrings.get(it.second, lang) }
        val names = VfStrings.weekdaysShort(lang)
        return d.joinToString(", ") { names[(it - 1).coerceIn(0, 6)] }
    }

    fun windowLabel(from: Int?, to: Int?, lang: UiLang): String? {
        if (from == null && to == null) return null
        WINDOW_PRESETS.firstOrNull { it.first == from && it.second == to }?.let { return VfStrings.get(it.third, lang) }
        return "${hhmm(from ?: 0)}–${hhmm(to ?: 1440)}"
    }

    fun hhmm(min: Int): String = "${(min / 60 % 24).toString().padStart(2, '0')}:${(min % 60).toString().padStart(2, '0')}"

    /** "Every day · 18:30 → Remind me: “Time for a walk.”" / "A task is overdue (1 or more) · Daytime → Quiet nudge". */
    fun summary(s: RuleSpec, lang: UiLang): String {
        val whenPart = buildString {
            val sig = RuleSignal.of(s.whenKind)
            if (sig == null) {
                append(daysLabel(s.days, lang)).append(" · ").append(hhmm(s.atMin))
            } else {
                append(whenLabel(s.whenKind, lang)).append(" (").append(thresholdLabel(sig, s.threshold, lang)).append(")")
                if (s.days.isNotEmpty()) append(" · ").append(daysLabel(s.days, lang))
                windowLabel(s.fromMin, s.toMin, lang)?.let { append(" · ").append(it) }
            }
        }
        val text = s.text.trim().let { if (it.length > 48) it.take(47) + "…" else it }
        return "$whenPart → ${actionLabel(s.action, lang)}: “$text”"
    }

    /** Dry-run fact label for a context key (falls back to the key's last segment, humanised). */
    fun factLabel(key: String, lang: UiLang): String = when (key) {
        RuleSignal.TASK_OVERDUE.key -> VfStrings.get(S.RULE_K_OVERDUE, lang)
        RuleSignal.HABIT_MISSED.key -> VfStrings.get(S.RULE_K_MISSED, lang)
        RuleSignal.FOCUS_LONG.key -> VfStrings.get(S.RULE_K_FOCUS, lang)
        RuleSignal.SLEEP_SHORT.key -> VfStrings.get(S.RULE_K_SLEEP, lang)
        RuleSignal.LOW_ENERGY.key -> VfStrings.get(S.RULE_K_ENERGY, lang)
        RuleSignal.LAPTOP_DRIFT.key -> VfStrings.get(S.RULE_K_DRIFT, lang)
        RuleSignal.SCREEN_TIME.key -> VfStrings.get(S.RULE_K_SCREEN, lang)
        else -> key.substringAfterLast('.').replace('_', ' ').replaceFirstChar { it.uppercase() }
    }

    fun blockerLabel(code: String, lang: UiLang): String = VfStrings.get(
        when (code) {
            "disabled" -> S.RULE_B_DISABLED
            "other_device" -> S.RULE_B_OTHER_DEVICE
            "muted" -> S.RULE_B_MUTED
            "cooldown" -> S.RULE_B_COOLDOWN
            "quiet_hours" -> S.RULE_B_QUIET
            "budget_full" -> S.RULE_B_BUDGET
            else -> S.RULE_B_NOMATCH
        },
        lang,
    )

    fun errorLabel(code: String, lang: UiLang): String = VfStrings.get(
        when (code) {
            "title" -> S.RULE_ERR_TITLE
            "text" -> S.RULE_ERR_TEXT
            "device" -> S.RULE_ERR_DEVICE
            else -> S.RULE_ERR_OTHER
        },
        lang,
    )

    fun templateLabel(id: String, lang: UiLang): String = VfStrings.get(
        when (id) {
            "evening_walk" -> S.RULE_TPL_EVENING_WALK
            "overdue_sweep" -> S.RULE_TPL_OVERDUE_SWEEP
            "focus_break" -> S.RULE_TPL_FOCUS_BREAK
            "short_sleep" -> S.RULE_TPL_SHORT_SLEEP
            "low_energy_walk" -> S.RULE_TPL_LOW_ENERGY_WALK
            "screen_cap" -> S.RULE_TPL_SCREEN_CAP
            "missed_habit" -> S.RULE_TPL_MISSED_HABIT
            "weekly_review" -> S.RULE_TPL_WEEKLY_REVIEW
            else -> S.RULE_TPL_BACK_TO_PLAN
        },
        lang,
    )

    fun deviceLabel(device: String, lang: UiLang): String = VfStrings.get(if (device == RuleDevices.DESK) S.RULE_DEV_DESK else S.RULE_DEV_PHONE, lang)
}
