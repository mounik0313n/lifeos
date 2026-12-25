package com.vaultflow.shared.connectors

import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.store.VaultFlowDatabase
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.LocalDate
import kotlinx.datetime.plus
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

/** Digital-wellbeing categories (deterministic package map; unknown packages are `other`). */
object UsageCategory {
    const val SOCIAL = "social"
    const val VIDEO = "video"
    const val WORK = "work"
    const val OTHER = "other"
    val ALL = listOf(SOCIAL, VIDEO, WORK, OTHER)

    private val social = listOf(
        "com.instagram.", "com.facebook.", "com.twitter.android", "com.zhiliaoapp.musically", "com.snapchat.",
        "com.whatsapp", "org.telegram.", "com.reddit.", "com.linkedin.", "com.pinterest", "com.sharechat.", "in.mohalla.",
        "com.discord", "com.threads", "com.instagram.barcelona",
    )
    private val video = listOf(
        "com.google.android.youtube", "com.netflix.", "in.startv.hotstar", "com.amazon.avod", "com.jio.media.",
        "com.mxtech.", "tv.twitch.", "com.spotify.", "com.google.android.apps.youtube.music", "app.revanced.",
    )
    private val work = listOf(
        "com.google.android.gm", "com.google.android.calendar", "com.google.android.apps.docs", "com.google.android.keep",
        "com.slack", "com.microsoft.teams", "com.microsoft.office.", "com.microsoft.outlook", "us.zoom.", "com.notion.",
        "com.github.", "com.atlassian.", "com.todoist", "com.vaultflow.", "com.google.android.apps.meetings",
        "com.google.android.apps.tasks", "com.termux",
    )

    fun of(pkg: String): String = when {
        social.any { pkg.startsWith(it) } -> SOCIAL
        video.any { pkg.startsWith(it) } -> VIDEO
        work.any { pkg.startsWith(it) } -> WORK
        else -> OTHER
    }
}

/** One IST day of phone screen time (whole minutes). [topApps] = up to 5 (package, minutes), largest first. */
data class UsageDay(
    val day: String,
    val totalMin: Long,
    val byCategory: Map<String, Long>,
    val topApps: List<Pair<String, Long>>,
)

/**
 * Read model over the hourly `usage.apps` hot-tier signals (§10: per-app minutes, no content), aggregated per
 * IST day and per [UsageCategory]. Query-side only (no extra table, nothing written): the `signals` read model
 * is already event-sourced and synced, so Desk sees the same numbers. Provenance `SENSOR:android.usage`.
 */
class UsageDailyReader(database: VaultFlowDatabase) {
    private val work = database.workQueries

    fun day(day: LocalDate, nowMs: Long): UsageDay {
        val from = HealthDailyReader.dayStartMs(day)
        val to = HealthDailyReader.dayStartMs(day.plus(DatePeriod(days = 1)))
        val perApp = linkedMapOf<String, Long>()
        for (row in work.selectSignalsBetween(SignalKinds.USAGE_APPS, from, to, nowMs).executeAsList()) {
            val d = runCatching { EventCodec.json.parseToJsonElement(row.data_) as JsonObject }.getOrNull() ?: continue
            val apps = d["apps"] as? JsonObject ?: continue
            for ((pkg, v) in apps) {
                val min = (v as? JsonPrimitive)?.longOrNull ?: continue
                perApp[pkg] = (perApp[pkg] ?: 0L) + min
            }
        }
        val byCat = UsageCategory.ALL.associateWith { 0L }.toMutableMap()
        perApp.forEach { (pkg, min) -> byCat[UsageCategory.of(pkg)] = byCat.getValue(UsageCategory.of(pkg)) + min }
        val top = perApp.entries.sortedWith(compareByDescending<Map.Entry<String, Long>> { it.value }.thenBy { it.key })
            .take(5).map { it.key to it.value }
        return UsageDay(day.toString(), perApp.values.sum(), byCat, top)
    }

    fun today(nowMs: Long): UsageDay = day(IstTime.toLocalDateTime(nowMs).date, nowMs)

    /** Average minutes per category over the [days] IST days ending yesterday (days with no data count as 0). */
    fun averageByCategory(nowMs: Long, days: Int = 7): Map<String, Long> {
        val today = IstTime.toLocalDateTime(nowMs).date
        val rows = (1..days).map { day(today.plus(DatePeriod(days = -it)), nowMs) }
        return UsageCategory.ALL.associateWith { c -> rows.sumOf { it.byCategory[c] ?: 0L } / days }
    }
}
