package com.vaultflow.shared.ui

import com.vaultflow.shared.health.HEALTH_DESTINATION_ID
import com.vaultflow.shared.ui.i18n.S
import com.vaultflow.shared.ui.kit.Tone

/** Phone Life destinations (built in androidCore's MainActivity). */
const val PHONE_LIFE_ID = "phone-life"
const val PHONE_DASH_ID = "phone-dash"

/** Phone hub ids: places in the bottom bar that are not a destination of their own. */
const val PHONE_HUB_LIFE_ID = "phone-hub-life"
const val PHONE_HUB_MORE_ID = "phone-hub-more"

/** One segmented tab inside a bottom-bar place ([id] = the destination it shows). */
data class NavSegment(val id: String, val label: S)

/** One row on the More page. */
data class HubRow(val id: String, val label: S, val caption: S)

/**
 * Platform bottom-nav layout (phone): the compact twin of [SidebarLayout]. Only the [bottom] ids are drawn in the
 * bar (hub ids get their label from [labels]). Every destination id keeps working (deep links, widgets,
 * notifications, selftests, [LocalVfNavigate]); while one is open the bar highlights its place ([highlight]).
 * A place with [segments] shows a segmented tab row; [moreId] is a list page of [moreRows] plus any destination
 * no place shows, so nothing is lost.
 */
data class BottomNavLayout(
    val bottom: List<String>,
    val labels: Map<String, S> = emptyMap(),
    val segments: Map<String, List<NavSegment>> = emptyMap(),
    val moreId: String? = null,
    val moreRows: List<HubRow> = emptyList(),
) {
    /** Child id → the bottom id it lives under (segment members and More rows). */
    val parentOf: Map<String, String> = buildMap {
        for ((place, segs) in segments) for (s in segs) put(s.id, place)
        moreId?.let { more -> for (r in moreRows) if (r.id !in this) put(r.id, more) }
    }

    /** The bottom id to highlight while [selectedId] is open; an id no place claims lives under More. */
    fun highlight(selectedId: String): String = when {
        selectedId in bottom -> selectedId
        else -> parentOf[selectedId] ?: moreId ?: selectedId
    }

    /** The segmented tabs to draw above [selectedId] (only members that exist; none when fewer than two). */
    fun segmentsFor(selectedId: String, present: Set<String>): List<NavSegment> {
        val segs = segments[highlight(selectedId)].orEmpty().filter { it.id in present }
        return if (segs.size >= 2) segs else emptyList()
    }

    /**
     * The destination to open for [id]: a place with segments opens [last] (its last-open member) when that still
     * exists, else itself when it is a destination (Plan), else its first present member (Life). Other ids: as given.
     */
    fun resolve(id: String, present: Set<String>, last: String? = null): String {
        val segs = segments[id].orEmpty().filter { it.id in present }
        if (segs.isEmpty()) return id
        return last?.takeIf { l -> segs.any { it.id == l } } ?: if (id in present) id else segs.first().id
    }

    /**
     * Android back from [current]: a More child goes back to the More page; any other screen goes to Now;
     * Now itself returns null (leave the app). Segment members (Plan/Goals, Life tabs) are peers, so back goes to Now.
     */
    fun backFrom(current: String): String? {
        if (current == VaultFlowTab.NOW.name) return null
        val more = moreId
        if (more != null && current != more && current !in bottom && highlight(current) == more) return more
        return VaultFlowTab.NOW.name
    }

    /** More page rows: the configured rows that exist, in order, then every other present id no place shows. */
    fun moreIds(present: List<String>): List<String> {
        val configured = moreRows.map { it.id }.filter { it in present }
        val placed = bottom.toSet() + segments.values.flatten().map { it.id } + configured + listOfNotNull(moreId)
        return configured + present.filter { it !in placed }.distinct()
    }
}

/** The phone's 5 calm places (docs/research/companion-2026-12-26.md §3). Desk keeps its own sidebar (DeskNav). */
object PhoneNav {
    val layout = BottomNavLayout(
        bottom = listOf(VaultFlowTab.NOW.name, VaultFlowTab.PLAN.name, VaultFlowTab.INBOX.name, PHONE_HUB_LIFE_ID, PHONE_HUB_MORE_ID),
        labels = mapOf(PHONE_HUB_LIFE_ID to S.NAV_LIFE, PHONE_HUB_MORE_ID to S.NAV_MORE),
        segments = mapOf(
            VaultFlowTab.PLAN.name to listOf(NavSegment(VaultFlowTab.PLAN.name, S.NAV_SEG_DAY), NavSegment(VaultFlowTab.GOALS.name, S.TITLE_GOALS)),
            PHONE_HUB_LIFE_ID to listOf(
                NavSegment(PHONE_LIFE_ID, S.NAV_SEG_AREAS),
                NavSegment(PHONE_DASH_ID, S.NAV_SEG_WEEK),
                NavSegment(HEALTH_DESTINATION_ID, S.NAV_SEG_HEALTH),
                NavSegment(SKILLS_DESTINATION_ID, S.NAV_SEG_SKILLS),
            ),
        ),
        moreId = PHONE_HUB_MORE_ID,
        moreRows = listOf(
            HubRow(VaultFlowTab.TODAY.name, S.NAV_TODAY, S.SUB_TODAY),
            HubRow(WORK_SYNC_PHONE_ID, S.WK_NAV, S.WK_SUB), // work-plan-sync: laptop time vs plan (via sync)
            HubRow(VaultFlowTab.VAULT.name, S.SEARCH_VAULT, S.MORE_SEARCH_CAP),
            HubRow(VaultFlowTab.ASK.name, S.NAV_ASK, S.MORE_ASK_CAP),
            HubRow(SETTINGS_ID, S.NAV_SETTINGS, S.SUB_SETTINGS),
            HubRow(VaultFlowTab.HEALTH.name, S.NAV_SYSTEM, S.MORE_SYSTEM_CAP),
            HubRow(VaultFlowTab.NIGHT.name, S.NAV_NIGHT, S.MORE_NIGHT_CAP),
            HubRow(RULES_DESTINATION_ID, S.NAV_RULES, S.RULE_SUB), // owner rules (2026-12-26)
            HubRow(ACTIVITY_DESTINATION_ID, S.NAV_ACTIVITY, S.ACT_SUB), // activity log (2026-12-26)
        ),
    )
}

/** One shell banner (warning, H2 failure, card) with its severity rank (higher = more severe). */
data class BannerSlot(val key: String, val rank: Int)

/** Severity rank of a banner tone: danger 3 · warning 2 · everything else 1. */
fun bannerRank(tone: Tone): Int = when (tone) {
    Tone.DANGER -> 3
    Tone.WARNING -> 2
    else -> 1
}

/**
 * Phone: at most [max] shell banners per screen, the most severe first (ties keep their order).
 * Returns the banners to draw and how many were hidden (shown as "+N more" → System).
 */
fun collapseBanners(slots: List<BannerSlot>, max: Int = 1): Pair<List<BannerSlot>, Int> {
    if (slots.size <= max) return slots to 0
    val shown = slots.withIndex().sortedWith(compareByDescending<IndexedValue<BannerSlot>> { it.value.rank }.thenBy { it.index }).take(max).map { it.value }
    return shown to slots.size - shown.size
}
