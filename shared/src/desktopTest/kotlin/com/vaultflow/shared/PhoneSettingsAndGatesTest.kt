package com.vaultflow.shared

import com.vaultflow.shared.brain.install.PhoneModelText
import com.vaultflow.shared.brain.llm.BrainStatus
import com.vaultflow.shared.brain.llm.ModelStatus
import com.vaultflow.shared.guardian.GuardianEngine
import com.vaultflow.shared.sync.PeerSyncState
import com.vaultflow.shared.sync.PhoneSyncPeer
import com.vaultflow.shared.sync.PhoneSyncUiState
import com.vaultflow.shared.sync.SyncSessionRecord
import com.vaultflow.shared.ui.AskMessages
import com.vaultflow.shared.ui.GuardianGates
import com.vaultflow.shared.ui.GuardianUiState
import com.vaultflow.shared.ui.NightUiState
import com.vaultflow.shared.ui.PhoneSettingsRows
import com.vaultflow.shared.ui.SettingsGates
import com.vaultflow.shared.ui.VaultFlowUiState
import com.vaultflow.shared.ui.lifePollDelayMs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Phone audit 2026-12-26: the Settings platform rows model (notification access, sync) and the capability gates that
 * hide phone dead ends (unpinned model install, Guardian probes / Deep check, Developer) while Desk keeps them.
 */
class PhoneSettingsAndGatesTest {
    private fun fmt(ms: Long) = "t$ms"

    @Test
    fun notificationAccessRowShowsGrantStateAndOpensSettings() {
        var opened = 0
        val off = PhoneSettingsRows.notificationAccess(granted = false) { opened++ }
        assertEquals("Notification access (UPI)", off.title)
        assertEquals("Not granted", off.status)
        assertFalse(off.ok)
        assertEquals(listOf("Allow"), off.actions.map { it.label })
        off.actions.single().onClick()
        assertEquals(1, opened)
        val on = PhoneSettingsRows.notificationAccess(granted = true) { opened++ }
        assertEquals("Granted", on.status)
        assertTrue(on.ok)
        assertEquals(listOf("Change"), on.actions.map { it.label })
    }

    @Test
    fun syncRowNotPairedOffersPairOnly() {
        var paired = 0
        val row = PhoneSettingsRows.sync(PhoneSyncUiState(ready = true, nodeId = "ph1"), linkInstalled = true, syncing = false, note = null, onPair = { paired++ }, onSyncNow = {}, formatTime = ::fmt)
        assertEquals("Not paired", row.status)
        assertTrue(row.body.startsWith("Not paired"))
        assertEquals(listOf("Pair"), row.actions.map { it.label })
        row.actions.single().onClick()
        assertEquals(1, paired)
    }

    @Test
    fun syncRowPairedShowsPeerLastSyncAndSyncNow() {
        var synced = 0
        val state = PhoneSyncUiState(
            ready = true,
            nodeId = "ph1",
            peers = listOf(PhoneSyncPeer("desk01", "192.168.1.5:47321", PeerSyncState("desk01", lastOkAtMs = 1_000L))),
            lastSession = SyncSessionRecord("desk01", "debounce", 2_000L, 40, 1, 3, 2, 0, 0, ok = true, error = null),
        )
        val row = PhoneSettingsRows.sync(state, linkInstalled = true, syncing = false, note = null, onPair = {}, onSyncNow = { synced++ }, formatTime = ::fmt)
        assertEquals("Paired", row.status)
        assertTrue(row.ok)
        assertEquals("Paired with desk01 · last sync t2000", row.body)
        assertEquals(listOf("Pair", "Sync now"), row.actions.map { it.label })
        row.actions.last().onClick()
        assertEquals(1, synced)

        val busy = PhoneSettingsRows.sync(state, linkInstalled = true, syncing = true, note = null, onPair = {}, onSyncNow = {}, formatTime = ::fmt)
        assertEquals("Syncing…", busy.status)
        assertEquals(listOf("Pair"), busy.actions.map { it.label })

        val failed = state.copy(peers = listOf(PhoneSyncPeer("desk01", "x", null)), lastSession = state.lastSession!!.copy(ok = false, error = "io"))
        val bad = PhoneSettingsRows.sync(failed, linkInstalled = true, syncing = false, note = "sync failed: io", onPair = {}, onSyncNow = {}, formatTime = ::fmt)
        assertEquals("Last sync failed", bad.status)
        assertFalse(bad.ok)
        assertEquals("Paired with desk01 · never synced · sync failed: io", bad.body)
    }

    @Test
    fun syncRowWithoutLinkOrBeforeStartHasNoSyncNow() {
        val state = PhoneSyncUiState(ready = true, peers = listOf(PhoneSyncPeer("desk01", "x", null)))
        val noLink = PhoneSettingsRows.sync(state, linkInstalled = false, syncing = false, note = null, onPair = {}, onSyncNow = {}, formatTime = ::fmt)
        assertEquals("Link missing", noLink.status)
        assertEquals(listOf("Pair"), noLink.actions.map { it.label })
        val starting = PhoneSettingsRows.sync(null, linkInstalled = true, syncing = false, note = null, onPair = {}, onSyncNow = {}, formatTime = ::fmt)
        assertEquals("Starting", starting.status)
        assertEquals(listOf("Pair"), starting.actions.map { it.label })
    }

    @Test
    fun syncNoteIsContentFree() {
        assertEquals("synced: sent 3, received 2", PhoneSettingsRows.syncNote(true, 1, 3, 2, null))
        assertEquals("no laptop reachable", PhoneSettingsRows.syncNote(true, 0, 0, 0, null))
        assertEquals("sync is not running yet", PhoneSettingsRows.syncNote(false, 0, 0, 0, "sync_disabled"))
        assertEquals("sync failed: connect", PhoneSettingsRows.syncNote(false, 1, 0, 0, "connect: refused 192.168.1.5"))
    }

    @Test
    fun unpinnedPhoneModelHidesInstallStartAndVerify() {
        // Phone with placeholder hashes in phone-models.json: one honest line, no Install button, no Start / Verify.
        assertEquals(PhoneModelText.UNPINNED, PhoneModelText.initialDetail(anyPinned = false))
        assertEquals(PhoneModelText.NOT_INSTALLED, PhoneModelText.initialDetail(anyPinned = true))
        val unpinned = BrainStatus(modelId = "gemma-4-e2b-it", model = ModelStatus.UNPINNED, detail = PhoneModelText.UNPINNED)
        val msg = AskMessages.unavailable(unpinned)
        assertEquals("On-device AI isn't set up yet — Ask uses the laptop when synced", msg)
        assertFalse(PhoneModelText.offersInstall(msg))
        assertFalse(PhoneModelText.showsBrainControls(unpinned.detail))
        // Pinned phone manifest (file not yet installed) still offers Install; Desk (no phone detail) keeps Start / Verify.
        assertTrue(PhoneModelText.offersInstall(AskMessages.unavailable(unpinned.copy(model = ModelStatus.MISSING, detail = PhoneModelText.NOT_INSTALLED))))
        assertTrue(PhoneModelText.showsBrainControls(PhoneModelText.NOT_INSTALLED))
        assertTrue(PhoneModelText.showsBrainControls(null))
        assertTrue(PhoneModelText.showsBrainControls("server_exit:1"))
    }

    @Test
    fun guardianProbesAndDeepCheckFollowTheProbeRunner() {
        val phone = GuardianEngine({ error("not opened in this test") }, emptyList(), { 0L })
        assertFalse(phone.state.value.probesWired)
        assertFalse(GuardianGates.showsProbes(phone.state.value))
        assertTrue(GuardianGates.showsProbes(GuardianUiState(available = true, probesWired = true)))
    }

    @Test
    fun developerSettingsOnlyWhereNightMindIsWired() {
        assertFalse(SettingsGates.showsDeveloper(VaultFlowUiState()))
        assertTrue(SettingsGates.showsDeveloper(VaultFlowUiState(night = NightUiState(available = true))))
    }

    @Test
    fun lifePollsFastUntilTheHubHasAModel() {
        assertEquals(2_000L, lifePollDelayMs(hasModel = false))
        assertEquals(60_000L, lifePollDelayMs(hasModel = true))
    }
}
