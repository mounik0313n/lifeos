package com.vaultflow.shared.ui

import com.vaultflow.shared.guide.guideSecondarySlots
import com.vaultflow.shared.guide.splitGuideButtons
import com.vaultflow.shared.health.HEALTH_DESTINATION_ID
import com.vaultflow.shared.money.MONEY_DESTINATION_ID
import com.vaultflow.shared.ui.kit.Tone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Phone navigation revamp: 5 calm places, child → place mapping, hub contents, one banner, Guide button overflow. */
class PhoneNavTest {
    private val l = PhoneNav.layout
    private val core = VaultFlowTab.entries.map { it.name }
    private val phoneExtras = listOf(PHONE_DASH_ID, PHONE_LIFE_ID, SKILLS_DESTINATION_ID, HEALTH_DESTINATION_ID)

    @Test
    fun fivePlacesInOrder() {
        assertEquals(listOf("NOW", "PLAN", "INBOX", PHONE_HUB_LIFE_ID, PHONE_HUB_MORE_ID), l.bottom)
    }

    @Test
    fun everyOldDestinationHighlightsItsPlace() {
        assertEquals("PLAN", l.highlight("GOALS"))
        assertEquals("PLAN", l.highlight("PLAN"))
        for (id in phoneExtras) assertEquals(PHONE_HUB_LIFE_ID, l.highlight(id), id)
        for (id in listOf("TODAY", "VAULT", "ASK", SETTINGS_ID, "HEALTH", "NIGHT")) assertEquals(PHONE_HUB_MORE_ID, l.highlight(id), id)
        assertEquals("INBOX", l.highlight("INBOX"))
        assertEquals(PHONE_HUB_MORE_ID, l.highlight("some-new-screen"), "an unclaimed destination lives under More")
        // Every core tab and phone screen is a bottom place or one tap below one (≤ 2 taps).
        for (id in core + phoneExtras + SETTINGS_ID) assertTrue(id in l.bottom || l.parentOf[id] in l.bottom, id)
    }

    @Test
    fun segmentsAndResolve() {
        val present = (core + phoneExtras + SETTINGS_ID).toSet()
        assertEquals(listOf("PLAN", "GOALS"), l.segmentsFor("GOALS", present).map { it.id })
        assertEquals(listOf(PHONE_LIFE_ID, PHONE_DASH_ID, HEALTH_DESTINATION_ID, SKILLS_DESTINATION_ID), l.segmentsFor(PHONE_DASH_ID, present).map { it.id })
        // Owner 2026-12-26: Money is gone from the phone UI (no Life segment, not under More).
        assertTrue(l.segments.values.flatten().none { it.id == MONEY_DESTINATION_ID } && l.moreRows.none { it.id == MONEY_DESTINATION_ID })
        assertTrue(l.segmentsFor("INBOX", present).isEmpty())
        assertTrue(l.segmentsFor("PLAN", present - "GOALS").isEmpty(), "one segment = no tab row")
        assertEquals(PHONE_LIFE_ID, l.resolve(PHONE_HUB_LIFE_ID, present))
        assertEquals(SKILLS_DESTINATION_ID, l.resolve(PHONE_HUB_LIFE_ID, present, last = SKILLS_DESTINATION_ID))
        assertEquals(PHONE_DASH_ID, l.resolve(PHONE_HUB_LIFE_ID, present - PHONE_LIFE_ID))
        assertEquals("PLAN", l.resolve("PLAN", present))
        assertEquals("GOALS", l.resolve("PLAN", present, last = "GOALS"))
        assertEquals("INBOX", l.resolve("INBOX", present, last = "PLAN"))
        assertEquals(PHONE_HUB_MORE_ID, l.resolve(PHONE_HUB_MORE_ID, present))
    }

    @Test
    fun moreHubListsTheShortListAndAnythingLeftOver() {
        val phone = core.filter { it != "NIGHT" } + phoneExtras + SETTINGS_ID // a list without Night
        // Day review (night-day-review): Night now shows on the phone too, listed after System.
        assertEquals(listOf("TODAY", "VAULT", "ASK", SETTINGS_ID, "HEALTH", "NIGHT"), l.moreIds(core + phoneExtras + SETTINGS_ID))
        assertEquals(listOf("TODAY", "VAULT", "ASK", SETTINGS_ID, "HEALTH"), l.moreIds(phone))
        assertEquals(listOf("TODAY", "VAULT", "ASK", SETTINGS_ID, "HEALTH", "NIGHT", "extra-x"), l.moreIds(core + phoneExtras + SETTINGS_ID + "extra-x"))
        assertTrue("HEALTH" !in l.moreIds(phone - "HEALTH"), "System only where Guardian runs")
        // work-plan-sync: More → Work right after Today when the phone wires it.
        assertEquals(listOf("TODAY", WORK_SYNC_PHONE_ID, "VAULT", "ASK", SETTINGS_ID, "HEALTH"), l.moreIds(phone + WORK_SYNC_PHONE_ID))
    }

    @Test
    fun bannersCollapseToTheMostSevere() {
        val slots = listOf(BannerSlot("c0", bannerRank(Tone.INFO)), BannerSlot("w0", bannerRank(Tone.WARNING)), BannerSlot("c1", bannerRank(Tone.DANGER)), BannerSlot("c2", bannerRank(Tone.DANGER)))
        val (shown, hidden) = collapseBanners(slots)
        assertEquals(listOf("c1"), shown.map { it.key }, "most severe, first of equals")
        assertEquals(3, hidden)
        assertEquals(slots.take(1) to 0, collapseBanners(slots.take(1)))
        assertEquals(emptyList<BannerSlot>() to 0, collapseBanners(emptyList()))
    }

    @Test
    fun bannerSlotsKeepDeskOrderAndRankVaultFailureHighest() {
        val s = VaultFlowUiState(
            warnings = listOf(WarningUiModel("w", "x", "s", "warn", com.vaultflow.shared.store.VAULT_OPEN_FAILED, 0)),
            cards = listOf(CardUiModel("k", "backup_overdue", null, "error", 0)),
        )
        val slots = bannerSlots(s, h2 = false)
        assertEquals(listOf("w0", "c0"), slots.map { it.key })
        assertEquals("w0", collapseBanners(slots).first.single().key)
    }

    @Test
    fun guideButtonsOverflowOnThePhoneOnly() {
        val b = listOf("Start", "Done", "Snooze", "Move")
        assertEquals(b to emptyList(), splitGuideButtons(b, compact = false))
        assertEquals(listOf("Start", "Done", "Snooze") to listOf("Move"), splitGuideButtons(b, compact = true))
        assertEquals(listOf("Start", "Done") to listOf("Snooze", "Move"), splitGuideButtons(b, compact = true, maxSecondary = guideSecondarySlots(1.3f)))
        assertEquals(listOf("Start", "Done") to emptyList(), splitGuideButtons(listOf("Start", "Done"), compact = true))
        assertEquals(2, guideSecondarySlots(1f))
        assertEquals(1, guideSecondarySlots(1.3f))
    }

    @Test
    fun backGoesUpOneLevelThenLeavesFromNow() {
        val l = PhoneNav.layout
        assertEquals(null, l.backFrom(VaultFlowTab.NOW.name))
        assertEquals(VaultFlowTab.NOW.name, l.backFrom(VaultFlowTab.INBOX.name))
        assertEquals(VaultFlowTab.NOW.name, l.backFrom(VaultFlowTab.PLAN.name))
        assertEquals(VaultFlowTab.NOW.name, l.backFrom(VaultFlowTab.GOALS.name)) // Plan segment: peer, not a child
        assertEquals(VaultFlowTab.NOW.name, l.backFrom(SKILLS_DESTINATION_ID)) // Life tab
        assertEquals(VaultFlowTab.NOW.name, l.backFrom(PHONE_HUB_MORE_ID))
        assertEquals(PHONE_HUB_MORE_ID, l.backFrom(SETTINGS_ID))
        assertEquals(PHONE_HUB_MORE_ID, l.backFrom(VaultFlowTab.TODAY.name))
        assertEquals(PHONE_HUB_MORE_ID, l.backFrom(VaultFlowTab.ASK.name))
        assertEquals(PHONE_HUB_MORE_ID, l.backFrom("some-unplaced-destination")) // lives under More
    }
}
