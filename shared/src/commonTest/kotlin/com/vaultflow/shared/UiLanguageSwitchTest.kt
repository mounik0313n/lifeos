package com.vaultflow.shared

import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.events.ProfileSetPayload
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.onboarding.OnboardingResult
import com.vaultflow.shared.onboarding.OnboardingService
import com.vaultflow.shared.onboarding.UserProfile
import com.vaultflow.shared.onboarding.UserProfileReader
import com.vaultflow.shared.store.AppendOutcome
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.VaultFlowRuntime
import com.vaultflow.shared.ui.VaultFlowIntent
import com.vaultflow.shared.ui.VaultFlowIntentHandler
import com.vaultflow.shared.ui.i18n.S
import com.vaultflow.shared.ui.i18n.UiLang
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Settings → Language end to end: intent → runtime → OnboardingService → EventStore (`profile.set`, USER) →
 * profile fold → UI state `language` → the labels a screen would draw. Undo restores the previous language.
 */
class UiLanguageSwitchTest {
    private val nowMs = IstTime.toEpochMs(LocalDateTime(LocalDate(2026, 12, 28), LocalTime(9, 0)))

    @Test
    fun switchingLanguageAppendsOneUndoableProfileEventAndRelabelsTheUi() = runBlockingTest {
        val db = createTestDatabase()
        val runtime = VaultFlowRuntime("n_lang", Dispatchers.Unconfined, { nowMs }, { db })
        runtime.start()
        runtime.awaitReady()
        runtime.refreshStateAwait()
        assertEquals("en", runtime.uiState.value.language)

        val handler = VaultFlowIntentHandler(runtime, CoroutineScope(Dispatchers.Unconfined), nanoTime = { 0L })
        handler.handle(VaultFlowIntent.SetLanguage("te"))?.join()

        assertEquals("te", runtime.uiState.value.language)
        assertEquals(UserProfile.LANG_TE, UserProfileReader(db).read().language)
        val events = db.vaultFlowQueries.selectAllEventsOrderedByHlc().executeAsList().filter { it.type == "profile.set" }
        assertEquals(1, events.size, "exactly one profile.set")
        val payload = EventCodec.decodePayload(events.single().payload) as ProfileSetPayload
        assertEquals(setOf(UserProfile.F_LANGUAGE), payload.changes.keys, "only the language field changes")
        assertEquals("user", events.single().actor)
        val lang = UiLang.fromCode(runtime.uiState.value.language)
        assertEquals("ఇప్పుడు", S.NAV_NOW.of(lang))
        assertEquals("ఇన్‌బాక్స్", S.NAV_INBOX.of(lang))

        // Same language again: nothing is written.
        val svc = OnboardingService(db, runtime.awaitReady().eventStore) { nowMs }
        val again = svc.setLanguage("te") as OnboardingResult.Saved
        assertNull(again.profileEventId)
        assertTrue(svc.setLanguage("fr") is OnboardingResult.Rejected)

        // Undo (the existing Command.Undo path) restores English.
        val out = runtime.awaitReady().eventStore.append(listOf(Command.Undo(com.vaultflow.shared.model.Id(events.single().id))), Actor.USER).single()
        assertTrue(out is AppendOutcome.Applied)
        runtime.refreshStateAwait()
        assertEquals("en", runtime.uiState.value.language)
        assertEquals("Now", S.NAV_NOW.of(UiLang.fromCode(runtime.uiState.value.language)))
    }
}
