package com.vaultflow.desk

import com.vaultflow.shared.connectors.CallLogMapper
import com.vaultflow.shared.connectors.ConnectorIds
import com.vaultflow.shared.connectors.ConnectorService
import com.vaultflow.shared.connectors.DeviceSignals
import com.vaultflow.shared.connectors.RawNotification
import com.vaultflow.shared.engines.WorkActivity
import com.vaultflow.shared.engines.WorkBucketing
import com.vaultflow.shared.events.FixedEventSnapshot
import com.vaultflow.shared.life.LifeHub
import com.vaultflow.shared.life.LifeResult
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.patterns.PatternsService
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.VaultFlowDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.time.LocalDate
import java.time.ZoneId

/**
 * `--selftest --phase patterns` (id 117): on the real file DB of a temp profile, 21 synthetic IST days
 * (2027-01-04 … 01-24) through the real paths: phone connector signals (health, usage, calls, mail metadata) and
 * calendar events as they arrive by sync, life logs, and the Desk WorkSensor timeline (`work.activity`) as the extra
 * Desk feature → [PatternsService] → insights → accept (habit) → hide (card dismiss) → Guide hint.
 * Prints ids and counts only (no content).
 */
internal fun runPatternsSelfTest(db: VaultFlowDatabase, nodeId: String): Int = runBlocking {
    val zone = ZoneId.of("Asia/Kolkata")
    fun ist(d: LocalDate, h: Int, m: Int = 0) = d.atTime(h, m).atZone(zone).toInstant().toEpochMilli()
    val start = LocalDate.of(2027, 1, 4)
    val clock = longArrayOf(ist(start, 7))
    val store = EventStore(db, node = nodeId, clockNowMs = { clock[0] }, ioDispatcher = Dispatchers.IO)
    val hub = LifeHub(db, store, { clock[0] }, DESK_AFFINITY)
    val connectors = ConnectorService(db, store, { clock[0] }, connectors = emptyList())
    val patterns: PatternsService = hub.patterns
    val day = 86_400_000L
    try {
        for (i in 0 until 21) {
            val d = start.plusDays(i.toLong())
            val weekday = d.dayOfWeek.value
            clock[0] = ist(d, 8)
            val prevLate = i > 0 && (i - 1) % 3 == 0
            connectors.ingest(ConnectorIds.HEALTH, listOf(DeviceSignals.healthDaily(d.toString(), 6000L + i, if (prevLate) 335L else 455L, null, clock[0])), ConnectorIds.caps(ConnectorIds.HEALTH), 30 * day)
            if (i % 3 == 0) {
                val w = ist(d, 23)
                connectors.ingest(ConnectorIds.USAGE, listOf(DeviceSignals.usage(w, w + 3_600_000L, mapOf("com.instagram.android" to 3_600_000L))), ConnectorIds.caps(ConnectorIds.USAGE), 30 * day)
            }
            if (weekday == 1 || weekday == 3) {
                store.append(listOf(Command.CreateFixedEvent(Id("cal-selftest-$i"), FixedEventSnapshot("Busy", ist(d, 10), ist(d, 14)), ConnectorIds.caps(ConnectorIds.CALENDAR))), Actor.SYSTEM)
            } else if (hub.service.logWorkout("gym", 30, at = ist(d, 7)) !is LifeResult.Ok) return@runBlocking fail("workout")
            if (weekday <= 5) {
                val cmds = mutableListOf<Command>()
                for ((h, mins) in listOf(9 to 60, 10 to 60, 14 to 20, 16 to 20, 17 to 15)) for (k in 0 until mins / 5) {
                    // The WorkSensor's own write path (one 5-min bucket of focused editor time).
                    cmds += WorkBucketing.recordCommand(WorkActivity(ist(d, h, k * 5), "code", "selftest", null, "selftest", null, 300), 300_000L, 30 * day)
                }
                store.append(cmds, Actor.SYSTEM)
            }
            connectors.ingest(ConnectorIds.CALL_LOG, listOf(CallLogMapper.signal(CallLogMapper.OUTGOING, ist(d, 12), 240, "0000000001", "selftest-salt")), ConnectorIds.caps(ConnectorIds.CALL_LOG), CallLogMapper.RETENTION_MS)
            connectors.onNotification(RawNotification("com.google.android.gm", "synthetic", "synthetic", ist(d, 11), "pst-$i"))
        }
        clock[0] = ist(start.plusDays(21), 9, 30)
        val report = patterns.report(clock[0])
        val ids = report.findings.map { it.id }
        if (report.dataDays != 21 || listOf("workout_meetings", "sleep_late_screen", "deep_peak").any { it !in ids }) return@runBlocking fail("insights days=${report.dataDays} ids=$ids")
        val rows = patterns.rows(clock[0]).filter { it.hasData }
        val first = rows.first()
        if (first.focusByHour[9] != 60 || first.callsCount != 1 || first.emailsCount != 1) return@runBlocking fail("features focus9=${first.focusByHour[9]} calls=${first.callsCount} mail=${first.emailsCount}")
        val ui = patterns.ui()
        if (ui.learning || ui.insights.size != 3) return@runBlocking fail("ui learning=${ui.learning} shown=${ui.insights.size}")
        val accepted = patterns.accept("workout_meetings") as? LifeResult.Ok ?: return@runBlocking fail("accept")
        if (db.goalsQueries.selectHabitById(accepted.id).executeAsOneOrNull() == null) return@runBlocking fail("habit_missing")
        if (patterns.hide("workout_meetings") !is LifeResult.Ok || patterns.ui().insights.any { it.id == "workout_meetings" }) return@runBlocking fail("hide")
        patterns.hide("sleep_late_screen")
        val hint = patterns.guideHint(clock[0])?.insightId
        if (hint != "deep_peak") return@runBlocking fail("guide_hint=$hint")
        println("DESK_SELFTEST_PATTERNS=PASS days=${report.dataDays} insights=$ids shown=${ui.insights.size} accepted=habit hidden=ok guide=$hint")
        0
    } catch (t: Throwable) {
        fail("${t::class.simpleName}")
    }
}

private fun fail(why: String): Int {
    println("DESK_SELFTEST_PATTERNS=FAIL $why")
    return 1
}
