package com.vaultflow.shared.connectors

import com.vaultflow.shared.jobs.sha256Hex
import com.vaultflow.shared.model.Id
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** Deterministic signal ids: a re-pull of the same window maps to the same id (deduped on ingest). */
object SignalIds {
    fun of(kind: String, key: String): Id = Id("sig-" + sha256Hex("$kind|$key").take(32))
}

/** Shared minimisation helpers (used by parsers AND re-applied by [SignalMinimizer] on ingest). */
object Minimize {
    private val accountRef = Regex("""(?i)\b(?:a/?c|acct|account)\b\.?\s*(?:no\.?)?\s*[x*]*\d*""")
    private val longDigits = Regex("""\d{4,}""")
    private val spaces = Regex("""\s+""")
    private val safeChars = Regex("""[^\p{L}\p{N} @._&'-]""")

    const val MAX_COUNTERPARTY = 40
    const val MAX_TITLE = 80

    /** Account references removed, digit runs ≥4 masked, odd characters dropped, ≤ 40 chars. */
    fun counterparty(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        var s = accountRef.replace(raw, " ")
        s = safeChars.replace(s, " ")
        s = longDigits.replace(s, "#")
        s = spaces.replace(s, " ").trim().trim('.', '-', '\'', '&', ' ')
        return s.take(MAX_COUNTERPARTY).trim()
    }

    fun title(raw: String?): String = spaces.replace(raw.orEmpty(), " ").trim().take(MAX_TITLE)
}

/**
 * Per-kind allowlist of keys, types and ranges (Slice 10 "connector minimisation"). Anything not on
 * the list is dropped; an out-of-range required value drops the whole signal (returns null). Unknown
 * kinds are dropped. Connectors build signals already minimised; this is the second, shared line.
 */
object SignalMinimizer {
    const val MAX_USAGE_APPS = 20
    private val pkgName = Regex("""^[A-Za-z0-9_.]{1,100}$""")
    private val isoDay = Regex("""^\d{4}-\d{2}-\d{2}$""")
    private val hexKey = Regex("""^[0-9a-f]{8,64}$""")
    private val apps = setOf("gpay", "phonepe", "paytm", "bhim", "sms", "bank", "amazonpay", "cred")

    fun minimize(s: Signal): Signal? {
        val d = s.data
        val out: JsonObject = when (s.kind) {
            SignalKinds.MONEY_UPI -> {
                val amount = d.long("amount_paise")?.takeIf { it in 1L..MAX_PAISE } ?: return null
                val dir = d.str("direction")?.takeIf { it == "debit" || it == "credit" } ?: return null
                val app = d.str("app")?.takeIf { it in apps } ?: return null
                buildJsonObject {
                    put("amount_paise", amount)
                    put("direction", dir)
                    put("counterparty", Minimize.counterparty(d.str("counterparty")))
                    put("app", app)
                }
            }
            SignalKinds.USAGE_APPS -> {
                val from = d.long("window_start") ?: return null
                val to = d.long("window_end")?.takeIf { it > from && it - from <= DAY_MS } ?: return null
                val perApp = (d["apps"] as? JsonObject).orEmpty().mapNotNull { (k, v) ->
                    val min = (v as? JsonPrimitive)?.longOrNull ?: return@mapNotNull null
                    if (!pkgName.matches(k) || min !in 1L..1440L) null else k to min
                }.sortedWith(compareByDescending<Pair<String, Long>> { it.second }.thenBy { it.first }).take(MAX_USAGE_APPS)
                buildJsonObject {
                    put("window_start", from)
                    put("window_end", to)
                    put("total_min", perApp.sumOf { it.second })
                    put("apps", buildJsonObject { perApp.forEach { (k, v) -> put(k, v) } })
                }
            }
            SignalKinds.DEVICE_BATTERY -> {
                val level = d.long("level")?.takeIf { it in 0L..100L } ?: return null
                val charging = (d["charging"] as? JsonPrimitive)?.booleanOrNull ?: return null
                buildJsonObject { put("level", level); put("charging", charging) }
            }
            SignalKinds.DEVICE_STORAGE -> {
                val total = d.long("total_mb")?.takeIf { it in 1L..MAX_MB } ?: return null
                val free = d.long("free_mb")?.takeIf { it in 0L..total } ?: return null
                buildJsonObject { put("free_mb", free); put("total_mb", total) }
            }
            SignalKinds.HEALTH_DAILY -> {
                val day = d.str("day")?.takeIf { isoDay.matches(it) } ?: return null
                val steps = d.long("steps")?.takeIf { it in 0L..200_000L }
                val sleep = d.long("sleep_min")?.takeIf { it in 0L..1440L }
                val hr = d.long("resting_hr")?.takeIf { it in 20L..250L }
                val active = d.long("active_min")?.takeIf { it in 0L..1440L }
                if (steps == null && sleep == null && hr == null && active == null) return null
                buildJsonObject {
                    put("day", day)
                    steps?.let { put("steps", it) }
                    sleep?.let { put("sleep_min", it) }
                    hr?.let { put("resting_hr", it) }
                    active?.let { put("active_min", it) }
                }
            }
            SignalKinds.CALENDAR_EVENT -> {
                val key = d.str("event_key")?.takeIf { hexKey.matches(it) } ?: return null
                val start = d.long("start_at") ?: return null
                val end = d.long("end_at")?.takeIf { it > start && it - start <= DAY_MS } ?: return null
                val title = Minimize.title(d.str("title")).ifEmpty { "Busy" }
                val attendees = (d.long("attendees") ?: 0L).coerceIn(0L, 500L)
                buildJsonObject {
                    put("event_key", key)
                    put("title", title)
                    put("start_at", start)
                    put("end_at", end)
                    put("attendees", attendees)
                }
            }
            SignalKinds.CALL_LOG -> {
                val dir = d.str("direction")?.takeIf { it in CallLogMapper.DIRECTIONS } ?: return null
                val start = d.long("start_at") ?: return null
                val dur = d.long("duration_sec")?.takeIf { it in 0L..DAY_MS / 1000 } ?: return null
                val key = d.str("contact_key")?.takeIf { hexKey.matches(it) } ?: return null
                buildJsonObject {
                    put("direction", dir)
                    put("start_at", start)
                    put("duration_sec", dur)
                    put("contact_key", key)
                }
            }
            SignalKinds.EMAIL_RECEIVED -> {
                val hour = d.long("hour_bucket")?.takeIf { MailNotificationMeta.isIstHourBucket(it) } ?: return null
                val app = d.str("app")?.takeIf { it in MailNotificationMeta.APPS.values } ?: return null
                val count = (d.long("count") ?: 1L).coerceIn(1L, 50L)
                buildJsonObject {
                    put("hour_bucket", hour)
                    put("app", app)
                    put("count", count)
                }
            }
            else -> return null
        }
        return s.copy(data = out, sensitivity = sensitivityOf(s.kind))
    }

    fun sensitivityOf(kind: String): String = when (kind) {
        SignalKinds.MONEY_UPI -> Signal.SENSITIVITY_MONEY
        SignalKinds.HEALTH_DAILY -> Signal.SENSITIVITY_HEALTH
        else -> Signal.SENSITIVITY_NORMAL
    }

    private fun JsonObject.long(k: String): Long? = (this[k] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull
    private fun JsonObject.str(k: String): String? = (this[k] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
    private fun JsonObject?.orEmpty(): Map<String, JsonElement> = this ?: emptyMap()

    const val MAX_PAISE = 1_000_000_000L // ₹1 crore
    private const val MAX_MB = 100_000_000L
    private const val DAY_MS = 86_400_000L
}

/** Typed builders the platform connectors use (so they never assemble JSON by hand). */
object DeviceSignals {
    private const val BATTERY_BUCKET_MS = 15 * 60_000L

    fun battery(level: Int, charging: Boolean, atMs: Long): Signal {
        val bucket = atMs - atMs % BATTERY_BUCKET_MS
        return Signal(SignalIds.of(SignalKinds.DEVICE_BATTERY, "$bucket"), ConnectorIds.DEVICE, SignalKinds.DEVICE_BATTERY, atMs,
            buildJsonObject { put("level", level); put("charging", charging) })
    }

    fun storage(freeMb: Long, totalMb: Long, atMs: Long): Signal {
        val bucket = atMs - atMs % (6 * 3_600_000L)
        return Signal(SignalIds.of(SignalKinds.DEVICE_STORAGE, "$bucket"), ConnectorIds.DEVICE, SignalKinds.DEVICE_STORAGE, atMs,
            buildJsonObject { put("free_mb", freeMb); put("total_mb", totalMb) })
    }

    /** [foregroundMs] per package for [windowStart, windowEnd); converted to whole minutes here. */
    fun usage(windowStart: Long, windowEnd: Long, foregroundMs: Map<String, Long>): Signal =
        Signal(SignalIds.of(SignalKinds.USAGE_APPS, "$windowStart"), ConnectorIds.USAGE, SignalKinds.USAGE_APPS, windowStart,
            buildJsonObject {
                put("window_start", windowStart)
                put("window_end", windowEnd)
                put("apps", buildJsonObject { foregroundMs.forEach { (pkg, ms) -> put(pkg, ms / 60_000L) } })
            })

    /**
     * One IST day of Health Connect aggregates. The id is keyed on the VALUES too: a re-pull with the same
     * numbers is deduped, a revised day (more steps later, late sleep sync) records a new signal and
     * [HealthDailyReader] takes the latest per day. [atMs] = pull time.
     */
    fun healthDaily(day: String, steps: Long?, sleepMin: Long?, restingHr: Long?, atMs: Long, activeMin: Long? = null): Signal =
        Signal(SignalIds.of(SignalKinds.HEALTH_DAILY, "$day|$steps|$sleepMin|$restingHr|$activeMin"), ConnectorIds.HEALTH, SignalKinds.HEALTH_DAILY, atMs,
            buildJsonObject {
                put("day", day)
                steps?.let { put("steps", it) }
                sleepMin?.let { put("sleep_min", it) }
                restingHr?.let { put("resting_hr", it) }
                activeMin?.let { put("active_min", it) }
            })

    /** Calendar instance → signal. [providerKey] (provider event id + begin) is hashed: no provider ids stored. */
    fun calendarEvent(providerKey: String, title: String?, startAt: Long, endAt: Long, attendees: Int, nowMs: Long): Signal {
        val key = sha256Hex("cal|$providerKey").take(32)
        return Signal(SignalIds.of(SignalKinds.CALENDAR_EVENT, key), ConnectorIds.CALENDAR, SignalKinds.CALENDAR_EVENT, nowMs,
            buildJsonObject {
                put("event_key", key)
                put("title", title.orEmpty())
                put("start_at", startAt)
                put("end_at", endAt)
                put("attendees", attendees)
            })
    }
}
