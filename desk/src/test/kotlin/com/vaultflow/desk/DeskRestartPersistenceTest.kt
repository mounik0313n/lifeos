package com.vaultflow.desk

import com.vaultflow.desk.sync.DeskSyncSettings
import com.vaultflow.desk.sync.DeskSyncSettingsStore
import com.vaultflow.shared.engines.DriftNudgeEngine
import com.vaultflow.shared.onboarding.UserProfileReader
import com.vaultflow.shared.rules.NudgeSink
import com.vaultflow.shared.rules.RulesEngine
import com.vaultflow.shared.store.DbState
import com.vaultflow.shared.store.DesktopDbFactory
import com.vaultflow.shared.store.VaultFlowDatabase
import com.vaultflow.shared.store.VaultFlowRuntime
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Desk feature audit 2026-12-26: two "launches" on the same real SQLCipher file profile.
 * Launch A changes settings (theme, nudges, language, sync, mutes) and creates items + a reminder, then quits.
 * Launch B (fresh runtime, fresh DeskReminders, fake clock) must see all of it, and the reminder must still ring;
 * then the tray actions (Reschedule, Snooze 10 min, Done) run through the real ReminderEngine → EventStore → read model.
 */
class DeskRestartPersistenceTest {
    private class Launch(val profile: File, val clock: AtomicLong) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val notices = DeskNotices()
        val reminders = DeskReminders(scope, { clock.get() }, notices, maxSleepMs = 50)
        private val driver = DesktopDbFactory(baseDir = profile).createDriver("vaultflow.db")
        val runtime = VaultFlowRuntime(
            nodeId = DeskProfile.loadOrCreateNodeId(profile),
            ioDispatcher = Dispatchers.IO,
            clockNowMs = { clock.get() },
            openDatabase = { VaultFlowDatabase(driver) },
            appLabel = "DESK",
            deviceAffinity = DESK_AFFINITY,
            onReminderScheduled = reminders::onScheduled,
            onReminderCancelled = reminders::onCancelled,
            onRemindersChanged = reminders::reconcile,
        )
        lateinit var ready: DbState.Ready

        suspend fun start(): Launch {
            runtime.start()
            ready = runtime.awaitReady()
            reminders.start(ready) {}
            return this
        }

        fun quit() {
            scope.cancel()
            driver.close()
        }
    }

    private suspend fun waitUntil(ms: Long = 20_000, cond: () -> Boolean): Boolean =
        withTimeoutOrNull(ms) { while (!cond()) delay(25); true } == true

    @Test
    fun settingsItemsAndRemindersSurviveARestartAndTheReminderStillRings() = runBlocking {
        val profile = Files.createTempDirectory("vf-desk-restart").toFile()
        val t0 = System.currentTimeMillis()
        try {
            // ---- Launch A ----
            val a = Launch(profile, AtomicLong(t0)).start()
            a.runtime.submitCapture("vf restart plain task", source = "desk_test")
            a.runtime.submitCapture("vf restart call plumber in 30 mins", source = "desk_test")
            a.runtime.setLanguage("te")
            val settings = DeskSettingsStore(profile)
            val base = settings.load().settings
            assertTrue(settings.save(base.copy(theme = "light", labs = true, maxNudgesPerDay = 1, quietHoursStart = "23:00", quietHoursEnd = "07:00")).isEmpty())
            DeskSyncSettingsStore(profile).save(DeskSyncSettings(enabled = true, bindAddress = "192.168.1.20", port = 47999, tailscale = false))
            DriftNudgeEngine(a.ready.database) { t0 }.mute("youtube", t0)
            RulesEngine(a.ready.database, a.ready.eventStore, { t0 }, NudgeSink { }).mute("drift", t0)
            val qa = a.ready.database.vaultFlowQueries
            val remA = qa.selectAllReminders().executeAsList().single { r -> r.item_id?.let { qa.selectItemById(it).executeAsOneOrNull()?.title } == "vf restart call plumber" }
            assertEquals(DESK_AFFINITY, remA.device_affinity)
            a.quit()

            // ---- Launch B: fresh process state, clock 5 min later ----
            val clock = AtomicLong(t0 + 5 * 60_000L)
            val b = Launch(profile, clock).start()
            val q = b.ready.database.vaultFlowQueries
            val titles = q.selectActiveItems().executeAsList().map { it.title }.toSet()
            assertTrue("vf restart plain task" in titles && "vf restart call plumber" in titles, "items after restart: $titles")
            assertEquals("te", UserProfileReader(b.ready.database).read().language, "language")
            val s = DeskSettingsStore(profile).load().settings
            assertEquals("light", s.theme, "theme")
            assertTrue(s.labs, "Settings → Labs survives a restart")
            assertEquals(1, s.maxNudgesPerDay, "nudges/day")
            assertEquals("23:00" to "07:00", s.quietHoursStart to s.quietHoursEnd, "quiet hours")
            val sync = DeskSyncSettingsStore(profile).load()
            assertEquals(DeskSyncSettings(enabled = true, bindAddress = "192.168.1.20", port = 47999, tailscale = false), sync, "sync")
            val mutes = DriftNudgeEngine(b.ready.database) { clock.get() }.mutedKeys()
            assertTrue("youtube" in mutes && "rule:drift" in mutes, "mutes: $mutes")

            // The reminder is re-armed on start and still rings at its time.
            assertTrue(waitUntil { q.selectLocalAlarmById(remA.id).executeAsOneOrNull() != null }, "re-armed after restart")
            clock.set(remA.fire_at + 1_000)
            assertTrue(waitUntil { q.selectReminderById(remA.id).executeAsOneOrNull()?.last_fired != null }, "fired after restart")
            val fired = assertNotNull(waitUntil { b.reminders.fired.value != null }.let { b.reminders.fired.value })
            assertEquals(remA.id, fired.reminderId)
            assertEquals("vf restart call plumber", fired.title)
            val notice = withTimeoutOrNull(5_000) { b.notices.channel.receive() }
            assertEquals(DeskNotice.Kind.REMINDER, notice?.kind)

            // Tray: Reschedule → task due + reminder move together.
            val opts = b.reminders.rescheduleOptions(clock.get())
            assertTrue(opts.isNotEmpty())
            val inHour = opts.first()
            val movedId = assertNotNull(b.reminders.reschedule(remA.id, inHour.atMs))
            val item = q.selectItemById(remA.item_id!!).executeAsOne()
            assertEquals(inHour.atMs, item.due_at, "due follows reschedule")
            assertEquals(1L, q.selectReminderById(remA.id).executeAsOne().cancelled, "old reminder cancelled")
            assertEquals(null, b.reminders.fired.value, "handled")

            // It rings again at the new time; Snooze 10 min → a one-shot that rings 10 min later.
            clock.set(inHour.atMs + 1_000)
            assertTrue(waitUntil { q.selectReminderById(movedId).executeAsOneOrNull()?.last_fired != null }, "rescheduled one rang")
            val snoozeId = b.reminders.snooze(movedId)
            val snoozed = q.selectReminderById(snoozeId).executeAsOne()
            assertEquals(clock.get() + 10 * 60_000L, snoozed.fire_at)
            assertTrue(waitUntil { q.selectLocalAlarmById(snoozeId).executeAsOneOrNull() != null }, "snooze armed")
            clock.addAndGet(10 * 60_000L + 1_000)
            assertTrue(waitUntil { q.selectReminderById(snoozeId).executeAsOneOrNull()?.last_fired != null }, "snooze rang")

            // Done → task done, reminder gone.
            b.reminders.done(snoozeId)
            assertEquals("done", q.selectItemById(remA.item_id!!).executeAsOne().status, "Done marks the task done")
            assertEquals(1L, q.selectReminderById(snoozeId).executeAsOne().cancelled, "Done cancels the reminder")
            b.quit()
        } finally {
            profile.deleteRecursively()
        }
    }
}
