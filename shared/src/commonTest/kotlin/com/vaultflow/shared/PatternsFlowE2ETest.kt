package com.vaultflow.shared

import com.vaultflow.shared.connectors.CallLogMapper
import com.vaultflow.shared.connectors.ConnectorIds
import com.vaultflow.shared.connectors.ConnectorService
import com.vaultflow.shared.connectors.DeviceSignals
import com.vaultflow.shared.connectors.MailNotificationMeta
import com.vaultflow.shared.connectors.RawNotification
import com.vaultflow.shared.connectors.SignalKinds
import com.vaultflow.shared.connectors.SignalMinimizer
import com.vaultflow.shared.connectors.UpiParseResult
import com.vaultflow.shared.events.FixedEventSnapshot
import com.vaultflow.shared.events.SignalRecordedPayload
import com.vaultflow.shared.events.WorkActivityData
import com.vaultflow.shared.guide.GuideKind
import com.vaultflow.shared.life.LifeHub
import com.vaultflow.shared.life.LifeResult
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.patterns.PatternsService
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.RecordSignalCommand
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.plus
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Personal patterns end to end (synthetic data only): connector signals + life logs + calendar events → EventStore →
 * Projector → read models → PatternFeatureReader → PatternsEngine → Dashboard model → accept → `habit.created`.
 * Also: call-log numbers are hashed, mail notifications keep no title or text.
 */
class PatternsFlowE2ETest {
    private val start = LocalDate(2027, 1, 4) // Monday
    private fun at(d: LocalDate, h: Int, m: Int = 0) = IstTime.toEpochMs(LocalDateTime(d, LocalTime(h, m)))

    private class Rig(var now: Long) {
        val db = createTestDatabase()
        val store = EventStore(db, node = "phone01", clockNowMs = { now })
        val hub = LifeHub(db, store, { now }, "phone")
        val connectors = ConnectorService(db, store, { now }, connectors = emptyList())
    }

    /** 21 days: Mon/Wed 4 h of meetings and no workout; late phone use every 3rd night → short sleep; Desk focus peaks 09–11. */
    private suspend fun Rig.seed() {
        for (i in 0 until 21) {
            val d = start.plus(DatePeriod(days = i))
            val wd = d.dayOfWeek.ordinal + 1
            now = at(d, 8)
            val prevLate = i > 0 && (i - 1) % 3 == 0
            connectors.ingest(ConnectorIds.HEALTH, listOf(DeviceSignals.healthDaily(d.toString(), 6000L + i * 10, if (prevLate) 330L + i % 2 * 10 else 450L + i % 3 * 5, null, now)), ConnectorIds.caps(ConnectorIds.HEALTH), 30L * DAY)
            if (i % 3 == 0) {
                val w = at(d, 23)
                connectors.ingest(ConnectorIds.USAGE, listOf(DeviceSignals.usage(w, w + HOUR, mapOf("com.instagram.android" to 60 * 60_000L))), ConnectorIds.caps(ConnectorIds.USAGE), 30L * DAY)
            }
            if (wd == 1 || wd == 3) {
                store.append(listOf(Command.CreateFixedEvent(Id("cal-e2e-$i"), FixedEventSnapshot("Review", at(d, 10), at(d, 14)), ConnectorIds.caps(ConnectorIds.CALENDAR))), Actor.SYSTEM)
            } else {
                assertIs<LifeResult.Ok>(hub.service.logWorkout("gym", 30, at = at(d, 7)))
            }
            if (wd <= 5) {
                val cmds = mutableListOf<Command>()
                for ((h, mins) in listOf(9 to 60, 10 to 60, 14 to 20, 16 to 20, 17 to 15)) {
                    for (k in 0 until mins / 5) {
                        val b = at(d, h, k * 5)
                        cmds += RecordSignalCommand(
                            Id("sig-work-$i-$h-$k"), SignalRecordedPayload.SOURCE_DESK_WORK_SENSOR, SignalRecordedPayload.KIND_WORK_ACTIVITY, b,
                            EventCodec.json.encodeToJsonElement(WorkActivityData.serializer(), WorkActivityData(app = "code", title = "PatternsEngine.kt", repo = "lifeos", seconds = 300, minutes = 5.0)) as JsonObject,
                            b + 30L * DAY,
                        )
                    }
                }
                store.append(cmds, Actor.SYSTEM)
            }
            // Two calls a day (metadata only) and three mail notifications.
            connectors.ingest(ConnectorIds.CALL_LOG, listOf(
                CallLogMapper.signal(CallLogMapper.OUTGOING, at(d, 12), 300, "+91 98765 43210", SALT),
                CallLogMapper.signal(CallLogMapper.INCOMING, at(d, 18), 120, "09876543210", SALT),
            ), ConnectorIds.caps(ConnectorIds.CALL_LOG), CallLogMapper.RETENTION_MS)
            for (k in 0 until 3) {
                assertEquals(UpiParseResult.MailCounted, connectors.onNotification(RawNotification(GMAIL, "Secret subject $k", "Private body text", at(d, 11, k * 7), "k$i-$k")))
            }
        }
        now = at(start.plus(DatePeriod(days = 21)), 9, 30) // Monday 2027-01-25, 09:30
    }

    @Test
    fun syntheticWeeksBecomeInsightsAndAcceptingCreatesAHabit() = runBlockingTest {
        val r = Rig(at(start, 7))
        r.seed()
        val report = r.hub.patterns.report(r.now)
        assertEquals(21, report.dataDays)
        val ids = report.findings.map { it.id }
        for (id in listOf("workout_meetings", "sleep_late_screen", "deep_peak")) assertTrue(id in ids, "$id missing from $ids")

        // Features came through the real read models.
        val rows = r.hub.patterns.rows(r.now).filter { it.hasData }
        assertEquals(21, rows.size)
        val mon = rows.first()
        assertEquals(240, mon.meetingMin)
        assertEquals(175, mon.deepWorkMin)
        assertEquals(2, mon.callsCount)
        assertEquals(7, mon.callMin)
        assertEquals(3, mon.emailsCount)
        assertEquals(60, mon.lateScreenMin)
        assertEquals(60, mon.focusByHour[9])

        // Dashboard model: up to 3 insights with evidence.
        val ui = r.hub.patterns.ui()
        assertFalse(ui.learning)
        assertEquals(3, ui.insights.size)
        assertTrue(ui.insights.all { it.evidence.startsWith("Based on ") && it.sentence.isNotBlank() })
        val top = ui.insights.first()
        assertEquals("workout_meetings", top.id)
        assertEquals("You worked out on 0 of 6 days with over 3 h of meetings, and on 15 of 15 lighter days.", top.sentence)

        // Accept → ONE habit.created event (Undoable) through the existing GoalsCommand.
        val accepted = assertIs<LifeResult.Ok>(r.hub.patterns.accept("workout_meetings"))
        val habit = r.db.goalsQueries.selectHabitById(accepted.id).executeAsOne()
        assertEquals("Short workout on busy days (15 min)", habit.title)
        assertEquals(15L, habit.duration_min)
        val ev = r.store.readAllRawEvents().last()
        assertEquals("habit.created", ev.type)
        assertEquals("user", ev.actor)
        assertIs<LifeResult.Rejected>(r.hub.patterns.accept("workout_meetings"), "same habit twice is refused")

        // Accepting the deep-work peak adds an ideal-week slot (existing slot.template.added).
        assertIs<LifeResult.Ok>(r.hub.patterns.accept("deep_peak"))
        assertEquals(listOf(9 * 60L), r.db.lifeQueries.selectLiveSlotTemplates().executeAsList().map { it.start_min })

        // Hide = the existing card-dismiss event; the insight leaves the Dashboard.
        assertIs<LifeResult.Ok>(r.hub.patterns.hide("workout_meetings"))
        assertTrue(r.hub.patterns.isHidden("workout_meetings"))
        assertFalse(r.hub.patterns.ui().insights.any { it.id == "workout_meetings" })
        assertEquals("coach.card.dismissed", r.store.readAllRawEvents().last().type)

        // Guide: the top visible insight joins the why only when relevant (deep-work peak at 09:30).
        r.hub.patterns.hide("sleep_late_screen")
        val hint = assertNotNull(r.hub.patterns.guideHint(r.now))
        assertEquals("deep_peak", hint.insightId)
        assertTrue(GuideKind.TASK in hint.kinds)
        assertNull(r.hub.patterns.guideHint(at(start.plus(DatePeriod(days = 21)), 15)), "15:00 is outside the peak window")
    }

    @Test
    fun beforeFourteenDaysTheDashboardSaysLearning() = runBlockingTest {
        val r = Rig(at(start, 7))
        for (i in 0 until 9) {
            val d = start.plus(DatePeriod(days = i))
            r.now = at(d, 8)
            assertIs<LifeResult.Ok>(r.hub.service.logWorkout("gym", 30, at = at(d, 7)))
        }
        r.now = at(start.plus(DatePeriod(days = 10)), 9)
        val ui = r.hub.patterns.ui()
        assertTrue(ui.learning)
        assertEquals(9, ui.dataDays)
        assertTrue(ui.insights.isEmpty())
        assertIs<LifeResult.Rejected>(r.hub.patterns.accept("workout_meetings"))
    }

    @Test
    fun callLogMapperHashesNumbers() = runBlockingTest {
        val a = CallLogMapper.contactKey(SALT, "+91 98765 43210")
        assertEquals(a, CallLogMapper.contactKey(SALT, "09876543210"), "+91 / 0 prefixes normalise to the same key")
        assertEquals(a, CallLogMapper.contactKey(SALT, "98765-43210"))
        assertFalse(a == CallLogMapper.contactKey("other-salt", "9876543210"), "the salt changes the key")
        assertFalse(a == CallLogMapper.contactKey(SALT, "9876543211"))
        assertEquals(32, a.length)
        val s = CallLogMapper.signal(CallLogMapper.INCOMING, 1_800_000_000_000, 95, "+91 98765 43210", SALT)
        val json = s.data.toString()
        assertFalse(json.contains("98765") || json.contains("43210") || json.contains("9876543210"), json)
        assertEquals(setOf("direction", "start_at", "duration_sec", "contact_key"), s.data.keys)
        assertNotNull(SignalMinimizer.minimize(s))

        val r = Rig(1_800_000_100_000)
        r.connectors.ingest(ConnectorIds.CALL_LOG, listOf(s), ConnectorIds.caps(ConnectorIds.CALL_LOG), CallLogMapper.RETENTION_MS)
        val ev = r.store.readAllRawEvents().single()
        assertFalse(ev.payloadBytes.decodeToString().contains("98765"))
        assertEquals(listOf(CapSource("CALLLOG")), EventCodec.decodeCaps(ev.caps))
        assertEquals(SignalKinds.CALL_LOG, r.db.workQueries.selectAllSignals().executeAsList().single().kind)
        // Malformed / unknown direction is dropped by the minimizer.
        assertNull(SignalMinimizer.minimize(s.copy(data = JsonObject(s.data + ("direction" to JsonPrimitive("voicemail"))))))
    }

    @Test
    fun emailMetadataDropsTitleAndText() = runBlockingTest {
        val r = Rig(1_800_000_000_000)
        val posted = IstTime.toEpochMs(LocalDateTime(2027, 1, 5, 14, 37))
        val n = RawNotification(GMAIL, "Offer letter from Acme", "Dear user, your salary is 12,00,000", posted, "0|com.google.android.gm|7|tag|1")
        assertEquals(UpiParseResult.MailCounted, r.connectors.onNotification(n))
        // Group summaries repeat their children: not counted.
        assertEquals(UpiParseResult.MailCounted, r.connectors.onNotification(n.copy(key = "summary", isGroupSummary = true)))
        val rows = r.db.workQueries.selectAllSignals().executeAsList()
        assertEquals(1, rows.size)
        val data = EventCodec.json.parseToJsonElement(rows.single().data_) as JsonObject
        assertEquals(setOf("hour_bucket", "app", "count"), data.keys)
        assertEquals(IstTime.toEpochMs(LocalDateTime(2027, 1, 5, 14, 0)), (data["hour_bucket"] as JsonPrimitive).content.toLong(), "IST hour bucket")
        for (e in r.store.readAllRawEvents()) {
            val text = e.payloadBytes.decodeToString()
            for (w in listOf("Offer", "Acme", "salary", "Dear", "12,00,000")) assertFalse(text.contains(w), "'$w' leaked into ${e.type}")
        }
        assertNull(MailNotificationMeta.signal(n.copy(pkg = "com.whatsapp")), "not a mail app")
        assertEquals(listOf(CapSource.notif(GMAIL)), EventCodec.decodeCaps(r.store.readAllRawEvents().single().caps))
    }

    @Test
    fun hidingAnUnknownInsightIsRefused() = runBlockingTest {
        val r = Rig(1_800_000_000_000)
        assertIs<LifeResult.Rejected>(r.hub.patterns.hide("not_a_test"))
        assertEquals("pattern:deep_peak", PatternsService.cardId("deep_peak"))
    }

    private companion object {
        const val SALT = "test-salt-0001"
        const val GMAIL = "com.google.android.gm"
        const val HOUR = 3_600_000L
        const val DAY = 86_400_000L
    }
}
