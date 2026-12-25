package com.vaultflow.shared.onboarding

import com.vaultflow.shared.engines.DayProfile
import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.events.ProfileSetPayload
import com.vaultflow.shared.store.VaultFlowDatabase
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

/**
 * The owner's profile from onboarding (USER provenance, `profile.set` events). A field that was never answered
 * keeps its default, so a skipped setup gives exactly the historic [DayProfile] defaults.
 * Times are IST minutes of day (display / scheduling only); [onboardedAt] is UTC epoch ms.
 */
data class UserProfile(
    val displayName: String = "",
    /** `en` | `te` | `hi`: the UI language (ui/i18n/VfStrings.kt; Settings → Language). */
    val language: String = LANG_EN,
    val wakeMin: Int = DEFAULT_WAKE_MIN,
    val sleepMin: Int = DEFAULT_SLEEP_MIN,
    val workStartMin: Int = DEFAULT_WORK_START_MIN,
    val workEndMin: Int = DEFAULT_WORK_END_MIN,
    /** ISO days 1 = Mon .. 7 = Sun. */
    val workDays: Set<Int> = DEFAULT_WORK_DAYS,
    val energyPeak: String = DayProfile.PEAK_MORNING,
    val onboardedAt: Long? = null,
) {
    val onboarded: Boolean get() = onboardedAt != null

    /**
     * Planner day profile: plan from wake to sleep, energy curve peaking at [energyPeak]. A sleep time at or before
     * the wake time (a night owl's 01:00) plans until 23:45. Every other [DayProfile] knob keeps its default.
     */
    fun dayProfile(base: DayProfile = DayProfile()): DayProfile {
        val start = wakeMin.coerceIn(0, LAST_START_MIN)
        val end = (if (sleepMin <= start) LAST_END_MIN else sleepMin).coerceIn(start + MIN_DAY_MIN, LAST_END_MIN)
        return base.copy(
            dayStartMin = start,
            dayEndMin = end,
            energyPeak = energyPeak,
            workStartMin = workStartMin,
            workEndMin = workEndMin,
            workDays = workDays,
        )
    }

    /** Field-name → stored JSON value, in the `profile.set` wire form. */
    fun toFields(): Map<String, JsonElement> = mapOf(
        F_NAME to JsonPrimitive(displayName),
        F_LANGUAGE to JsonPrimitive(language),
        F_WAKE to JsonPrimitive(wakeMin),
        F_SLEEP to JsonPrimitive(sleepMin),
        F_WORK_START to JsonPrimitive(workStartMin),
        F_WORK_END to JsonPrimitive(workEndMin),
        F_WORK_DAYS to JsonPrimitive(workDays.sorted().joinToString(",")),
        F_PEAK to JsonPrimitive(energyPeak),
        F_ONBOARDED_AT to (onboardedAt?.let(::JsonPrimitive) ?: JsonNull),
    )

    companion object {
        const val LANG_EN = "en"
        const val LANG_TE = "te"
        const val LANG_HI = "hi"
        val LANGUAGES = listOf(LANG_EN, LANG_TE, LANG_HI)

        const val DEFAULT_WAKE_MIN = 6 * 60 + 30
        const val DEFAULT_SLEEP_MIN = 22 * 60 + 30
        const val DEFAULT_WORK_START_MIN = 10 * 60
        const val DEFAULT_WORK_END_MIN = 18 * 60
        val DEFAULT_WORK_DAYS = setOf(1, 2, 3, 4, 5)
        private const val LAST_START_MIN = 22 * 60
        private const val LAST_END_MIN = 23 * 60 + 45
        private const val MIN_DAY_MIN = 60

        const val F_NAME = "display_name"
        const val F_LANGUAGE = "language"
        const val F_WAKE = "wake_min"
        const val F_SLEEP = "sleep_min"
        const val F_WORK_START = "work_start_min"
        const val F_WORK_END = "work_end_min"
        const val F_WORK_DAYS = "work_days"
        const val F_PEAK = "energy_peak"
        const val F_ONBOARDED_AT = "onboarded_at"
        val FIELDS = listOf(F_NAME, F_LANGUAGE, F_WAKE, F_SLEEP, F_WORK_START, F_WORK_END, F_WORK_DAYS, F_PEAK, F_ONBOARDED_AT)

        /** Builds a profile from folded field values; a missing or malformed field keeps its default. */
        fun fromFields(f: Map<String, JsonElement?>): UserProfile {
            fun str(k: String): String? = (f[k] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            fun int(k: String): Int? = (f[k] as? JsonPrimitive)?.longOrNull?.toInt()?.takeIf { it in 0 until 24 * 60 }
            val d = UserProfile()
            return UserProfile(
                displayName = str(F_NAME) ?: d.displayName,
                language = str(F_LANGUAGE)?.takeIf { it in LANGUAGES } ?: d.language,
                wakeMin = int(F_WAKE) ?: d.wakeMin,
                sleepMin = int(F_SLEEP) ?: d.sleepMin,
                workStartMin = int(F_WORK_START) ?: d.workStartMin,
                workEndMin = int(F_WORK_END) ?: d.workEndMin,
                workDays = str(F_WORK_DAYS)?.split(',')?.mapNotNull { s -> s.trim().toIntOrNull()?.takeIf { it in 1..7 } }?.toSet() ?: d.workDays,
                energyPeak = str(F_PEAK)?.takeIf { it in PEAKS } ?: d.energyPeak,
                onboardedAt = (f[F_ONBOARDED_AT] as? JsonPrimitive)?.longOrNull,
            )
        }

        val PEAKS = listOf(DayProfile.PEAK_MORNING, DayProfile.PEAK_AFTERNOON, DayProfile.PEAK_EVENING)
    }
}

/**
 * Read model for [UserProfile]: a pure per-field last-writer-wins fold of the `profile.set` events by HLC.
 * HLC text is fixed width, so lexical order == HLC order and ANY input order (live, shuffled replay, synced from
 * the other device) folds to the same profile. Undo events are ordinary `profile.set` events (swapped before/after).
 */
object ProfileFold {
    data class Entry(val hlc: String, val payload: ProfileSetPayload)

    fun fields(entries: List<Entry>): Map<String, JsonElement?> {
        val out = linkedMapOf<String, JsonElement?>()
        for (e in entries.sortedBy { it.hlc }) for ((field, change) in e.payload.changes) out[field] = change.after
        return out
    }

    fun profile(entries: List<Entry>): UserProfile = UserProfile.fromFields(fields(entries))
}

/** Reads the folded profile from the event log of [database]. Cheap: a handful of events, indexed by entity. */
class UserProfileReader(private val database: VaultFlowDatabase) {
    fun entries(): List<ProfileFold.Entry> = database.onboardingQueries.selectProfileEvents().executeAsList().mapNotNull { row ->
        (runCatching { EventCodec.decodePayload(row.payload) }.getOrNull() as? ProfileSetPayload)?.let { ProfileFold.Entry(row.hlc, it) }
    }

    fun read(): UserProfile = ProfileFold.profile(entries())

    /** Current stored value of one profile field (undo conflict check); null when never set. */
    fun fieldValue(field: String): JsonElement? = ProfileFold.fields(entries())[field]

    /** Planner day profile from the owner's answers (defaults when setup was skipped). */
    fun dayProfile(): DayProfile = read().dayProfile()
}
