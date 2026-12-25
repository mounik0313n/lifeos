package com.vaultflow.shared.life

import com.vaultflow.shared.engines.HabitSchedule
import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.store.Medications
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.minus
import kotlinx.datetime.plus
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer

/** A medication as the engines see it (read model row, decoded). Names are USER text; never dosing advice. */
data class Med(
    val id: String,
    val name: String,
    val dose: String,
    val times: List<LocalTime>,
    val schedule: String,
    val startDay: LocalDate,
    val endDay: LocalDate?,
    val pillsOnHand: Int?,
    val pillsSetAt: Long?,
    val withFood: Boolean,
    val active: Boolean,
) {
    val label: String get() = if (dose.isBlank()) name else "$name $dose"

    companion object {
        fun from(r: Medications): Med? {
            val times = MedSchedule.decodeTimes(r.times)
            val start = runCatching { LocalDate.parse(r.start_day) }.getOrNull() ?: return null
            return Med(
                id = r.id, name = r.name, dose = r.dose, times = times, schedule = r.schedule, startDay = start,
                endDay = r.end_day?.let { runCatching { LocalDate.parse(it) }.getOrNull() },
                pillsOnHand = r.pills_on_hand?.toInt(), pillsSetAt = r.pills_set_at, withFood = r.with_food != 0L,
                active = r.status == "active" && r.deleted == 0L,
            )
        }
    }
}

/** Adherence over a window: only slots whose grace has passed (or that have a statement) count. */
data class Adherence(val taken: Int, val skipped: Int, val missed: Int) {
    val counted: Int get() = taken + skipped + missed
    /** null when nothing was due yet. */
    val percent: Int? get() = if (counted == 0) null else (taken * 100 + counted / 2) / counted
}

/**
 * Deterministic medication schedule math in IST (no clock, no I/O). Times are `HH:mm` IST; slots are
 * UTC epoch ms. Reminders reuse Flow D: one recurring reminder per time of day, id `med:<medId>:<HHmm>`,
 * channel [CHANNEL] (snoozes copy the channel, so a snoozed dose is still recognised on Done).
 */
object MedSchedule {
    const val CHANNEL = "medication"

    /**
     * §7: only the affinity device arms OS alarms. Medication reminders always ring on the phone (the device
     * the owner carries), wherever the medication was added; a Desk-added medication syncs and the phone
     * arms it (reconcile after sync, re-arm on start / Guardian). Desk shows the Life screen but never rings for meds.
     */
    const val REMINDER_AFFINITY = "phone"
    const val REMINDER_PREFIX = "med:"
    /** A slot counts as missed only after this grace (until then it is "due"). */
    const val GRACE_MS = 2L * 3_600_000L
    const val MAX_TIMES = 8
    private const val DAY_MS = 86_400_000L

    private val timeToken = Regex("""(?i)^(\d{1,2})(?:[:.](\d{2}))?\s*(am|pm)?$""")
    private val timesSer = ListSerializer(String.serializer())

    /** "8:00, 21:00" / "8am 9pm" / "08.30" → sorted distinct `HH:mm`, or null if anything is invalid. */
    fun parseTimes(raw: String): List<String>? {
        val tokens = raw.split(',', ';', ' ', '/').map { it.trim() }.filter { it.isNotEmpty() }
            .fold(mutableListOf<String>()) { acc, t ->
                if ((t.equals("am", true) || t.equals("pm", true)) && acc.isNotEmpty()) acc[acc.size - 1] = acc.last() + t else acc += t
                acc
            }
        if (tokens.isEmpty() || tokens.size > MAX_TIMES) return null
        val out = tokens.map { tok ->
            val m = timeToken.matchEntire(tok) ?: return null
            var h = m.groupValues[1].toInt()
            val min = m.groupValues[2].ifEmpty { "0" }.toInt()
            when (m.groupValues[3].lowercase()) {
                "am" -> { if (h !in 1..12) return null; if (h == 12) h = 0 }
                "pm" -> { if (h !in 1..12) return null; if (h != 12) h += 12 }
            }
            if (h !in 0..23 || min !in 0..59) return null
            "${h.toString().padStart(2, '0')}:${min.toString().padStart(2, '0')}"
        }
        return out.distinct().sorted()
    }

    fun encodeTimes(times: List<String>): String = EventCodec.json.encodeToString(timesSer, times)

    fun decodeTimes(raw: String): List<LocalTime> =
        runCatching { EventCodec.json.decodeFromString(timesSer, raw) }.getOrDefault(emptyList())
            .mapNotNull { runCatching { LocalTime.parse(it) }.getOrNull() }.distinct().sorted()

    fun hhmm(t: LocalTime): String = "${t.hour.toString().padStart(2, '0')}:${t.minute.toString().padStart(2, '0')}"

    fun reminderId(medId: String, t: LocalTime): String = "$REMINDER_PREFIX$medId:${hhmm(t).replace(":", "")}"

    /** `med:<medId>:<HHmm>` → (medId, time), or null for any other id (e.g. a snooze). */
    fun parseReminderId(id: String): Pair<String, LocalTime>? {
        if (!id.startsWith(REMINDER_PREFIX)) return null
        val rest = id.removePrefix(REMINDER_PREFIX)
        val medId = rest.substringBeforeLast(':', "")
        val hm = rest.substringAfterLast(':', "")
        if (medId.isEmpty() || hm.length != 4) return null
        val t = runCatching { LocalTime(hm.take(2).toInt(), hm.drop(2).toInt()) }.getOrNull() ?: return null
        return medId to t
    }

    /** Reminder RRULE for a day schedule (validated by [HabitSchedule]). */
    fun rrule(schedule: String): String {
        val days = HabitSchedule.parse(schedule) ?: DayOfWeek.entries.toSet()
        if (days.size == 7) return "FREQ=DAILY"
        val tok = DayOfWeek.entries.filter { it in days }.joinToString(",") { it.name.take(2) }
        return "FREQ=WEEKLY;BYDAY=$tok"
    }

    fun isScheduledOn(m: Med, day: LocalDate): Boolean =
        day >= m.startDay && (m.endDay == null || day <= m.endDay) && HabitSchedule.matches(m.schedule, day)

    /** Every slot of [m] in [fromMs, toMs), ascending. Bounded to 62 days. */
    fun slots(m: Med, fromMs: Long, toMs: Long): List<Long> {
        if (toMs <= fromMs || m.times.isEmpty()) return emptyList()
        val out = mutableListOf<Long>()
        var day = IstTime.toLocalDateTime(fromMs).date
        val last = IstTime.toLocalDateTime(toMs - 1).date
        var guard = 0
        while (day <= last && guard++ < 62) {
            if (isScheduledOn(m, day)) {
                for (t in m.times) {
                    val ms = IstTime.toEpochMs(LocalDateTime(day, t))
                    if (ms in fromMs until toMs) out += ms
                }
            }
            day = day.plus(DatePeriod(days = 1))
        }
        return out
    }

    /** First slot of time-of-day [t] strictly after [nowMs] (the series anchor), or null if the course has ended. */
    fun nextFireAt(m: Med, t: LocalTime, nowMs: Long): Long? {
        var day = maxOf(IstTime.toLocalDateTime(nowMs).date, m.startDay)
        repeat(8) {
            if (m.endDay != null && day > m.endDay) return null
            if (isScheduledOn(m, day)) {
                val ms = IstTime.toEpochMs(LocalDateTime(day, t))
                if (ms > nowMs) return ms
            }
            day = day.plus(DatePeriod(days = 1))
        }
        return null
    }

    /**
     * The slot a notification "Done" refers to: the latest slot at or before now (+1 min) within the last 24 h,
     * restricted to [onlyTime] when the reminder id names one. Null = nothing was due.
     */
    fun slotForDone(m: Med, nowMs: Long, onlyTime: LocalTime?): Long? {
        val all = slots(m, nowMs - DAY_MS, nowMs + 60_000L + 1)
        return all.filter { onlyTime == null || IstTime.toLocalDateTime(it).time == onlyTime }.maxOrNull()
    }

    /** taken/skipped/missed over [fromMs, toMs) given the per-slot statements. */
    fun adherence(m: Med, statements: Map<Long, String>, fromMs: Long, toMs: Long, nowMs: Long): Adherence {
        var taken = 0
        var skipped = 0
        var missed = 0
        for (s in slots(m, fromMs, toMs)) {
            when (statements[s]) {
                "taken" -> taken++
                "skipped" -> skipped++
                else -> if (s + GRACE_MS <= nowMs) missed++
            }
        }
        return Adherence(taken, skipped, missed)
    }

    /** Doses left (pills on hand minus doses taken since the count was set), or null when not tracked. */
    fun remaining(m: Med, takenSinceSet: Int): Int? = m.pillsOnHand?.let { (it - takenSinceSet).coerceAtLeast(0) }

    /** Low when ≤ 3 days of doses are left (dosesPerDay = number of daily times). */
    fun isLow(m: Med, remaining: Int?): Boolean = remaining != null && m.times.isNotEmpty() && remaining <= 3 * m.times.size

    fun dayStartMs(day: LocalDate): Long = IstTime.toEpochMs(LocalDateTime(day, LocalTime(0, 0)))

    fun yesterday(nowMs: Long): LocalDate = IstTime.toLocalDateTime(nowMs).date.minus(DatePeriod(days = 1))
}
