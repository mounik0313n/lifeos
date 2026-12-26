package com.vaultflow.shared.life

import com.vaultflow.shared.guide.WorkLifeScoreSource
import com.vaultflow.shared.health.HEALTH_DESTINATION_ID
import com.vaultflow.shared.health.HealthService
import com.vaultflow.shared.health.VitalKind
import com.vaultflow.shared.money.IndianRupee
import com.vaultflow.shared.money.MONEY_DESTINATION_ID
import com.vaultflow.shared.money.MoneyService

/**
 * Final audit 2026-12-26: the Dashboard's health / money / work-life tiles. [DashboardFeed] had no
 * implementation when the lanes merged, so those cards never showed. Read models only (no writes): each feed
 * builds the owning lane's own read service on the hub's database. Numbers are shown on the owner's own screen;
 * nothing here reaches the Planner (money / health consent gates are unchanged).
 */
object CompanionDashboardFeeds {
    fun all(hub: LifeHub, workLife: () -> WorkLifeScoreSource?): List<DashboardFeed> = listOf(health(hub), workLife(workLife)) // Money tile removed from the UI (owner 2026-12-26); money() kept for old data

    fun health(hub: LifeHub): DashboardFeed = DashboardFeed { now ->
        val v = HealthService(hub.database, hub.eventStore, { now }).view(now)
        val latest = v.recentVitals.mapNotNull { r -> r.reading()?.let { r to it } }
        val bp = latest.firstOrNull { it.second.kind == VitalKind.BP }
        if (v.bmi == null && latest.isEmpty()) return@DashboardFeed emptyList() // nothing logged yet: no empty card
        val lines = buildList {
            v.bmi?.let { add("BMI ${com.vaultflow.shared.health.HealthMath.fmt(it.bmi)} · ${it.category.label}") }
            for ((_, r) in latest.distinctBy { it.second.kind }.take(2)) add("${VitalKind.label(r.kind)} ${r.display()}")
            if (v.checkinDue != null) add("Check-in due")
        }
        listOf(DashboardTile("health", "My health", bp?.second?.display() ?: v.bmi?.let { com.vaultflow.shared.health.HealthMath.fmt(it.bmi) } ?: "—", lines, HEALTH_DESTINATION_ID, attention = v.cards.isNotEmpty()))
    }

    fun money(hub: LifeHub): DashboardFeed = DashboardFeed { now ->
        val s = MoneyService(hub.database, hub.eventStore).summary(now)
        if (s.last30Days.debits == 0 && s.last30Days.credits == 0) emptyList()
        else listOf(
            DashboardTile(
                "money", "Money today", IndianRupee.formatWhole(s.today.spentPaise),
                listOf("Last 7 days: ${IndianRupee.formatWhole(s.last7Days.spentPaise)} spent", "Last 30 days: ${IndianRupee.formatWhole(s.last30Days.spentPaise)} spent"),
                MONEY_DESTINATION_ID,
            ),
        )
    }

    fun workLife(source: () -> WorkLifeScoreSource?): DashboardFeed = DashboardFeed { now ->
        val w = source()?.workLifeToday(now) ?: return@DashboardFeed emptyList()
        if (w.score == null) emptyList()
        else listOf(DashboardTile("worklife", "Work-life", "${w.score}/100", w.parts.sortedBy { it.score }.take(3).map { "${it.name}: ${it.detail}" }))
    }
}
