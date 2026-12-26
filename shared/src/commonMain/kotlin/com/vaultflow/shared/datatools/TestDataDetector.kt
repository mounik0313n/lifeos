package com.vaultflow.shared.datatools

/**
 * Recognises items that automated tests and debug hooks put into a REAL vault (owner decision 2026-12-26:
 * "remove only test-made data"). Pure: no I/O, no clock. Two rules, in this order, and nothing fuzzy:
 *
 * 1. **Provenance.** The item's capture (`capture.received` in the same saga, else the event just before
 *    the `item.created` on the same node) carries a source only harness, selftest or probe code sets
 *    ([TEST_SOURCES]).
 * 2. **Exact harness text.** The capture's raw text, or the item's title or body, is EXACTLY one of the
 *    strings the scripts type ([EXACT_TEXTS], trimmed, case-insensitive, whole string; `{n}` = 1–3 digits,
 *    `{nnnn}` = exactly 4 digits).
 *
 * The owner's own captures ("Call mom", "test my bp", "vf test" on its own) never match: a word in common
 * is not enough, the whole text must be a harness string. `TestDataHarnessSyncTest` keeps the list in step
 * with every harness literal in every `.ps1` under `scripts/`, the Desk `*SelfTest*.kt` files and the Android debug
 * hooks, plus the strings older harness versions typed.
 */
object TestDataDetector {
    /** Capture sources set only by debug hooks, Desk selftests and the Guardian sandbox probe. */
    val TEST_SOURCES: Set<String> = setOf(SOURCE_DEBUG, "desk_selftest", "guardian_probe", "selftest", "harness")

    /** Every literal capture text the phone harness and Desk selftests type. */
    val EXACT_TEXTS: List<String> = listOf(
        // scripts/phone-test.ps1 (typed into the real capture box)
        "vf doze default in 2 minutes",
        "vf doze unoptimized in 2 minutes",
        "vf doze restricted in 2 minutes",
        "vf widget done check in 3 minutes",
        "vf lat {n} today",
        "vf test in 2 minutes",
        "vf test kal 5 baje",
        "vf test 6pm",
        "vf test subah 8 baje",
        "vf locked fire in 2 minutes",
        "vf missed check in 20 seconds",
        "vf notif check in 1 minute", // P0-2 reminder title leg
        "vf share check", // P0-3 share leg (am start … SEND text/plain)
        "SYNTHETIC sync check", // phone-test.ps1 manual sync step
        // Older phone-test.ps1 versions (f285fca, 39856c0): still in vaults synced from the phone
        "vf doze check in 2 minutes",
        "vf survival check in 5 minutes",
        "vf missed check in 1 minute",
        // Titles those captures leave once the date words are parsed out ("vf test" alone is NOT here: owner text)
        "vf doze check",
        "vf survival check",
        "vf notif check",
        "vf missed check",
        "vf widget done check",
        "vf locked fire",
        "vf doze default",
        "vf doze unoptimized",
        "vf doze restricted",
        "vf lat {n}",
        // scripts/qa/emulator-desk-sync.ps1
        "vf emu sync p2d {nnnn}",
        // Hand-typed sync checks during pairing (2026-12-26)
        "test from laptop",
        "test from phone",
        "test from desk",
        // Desk selftests (normally a temp profile and source=desk_selftest; kept for older runs)
        "vf desk selftest tomorrow",
        "vf desk selftest",
        "vf desk plan selftest",
        "vf desk reminder selftest in 15 mins",
        "vf desk reminder selftest",
        "vf desk tray selftest in 5 mins",
        "vf desk tray selftest",
        "vf desk selftest goal",
        "vf desk selftest project",
        "vf desk selftest linked task",
        "vf desk selftest habit",
        "vf vault selftest: call the plumber",
        "vf vault selftest: renew bike insurance",
        "note: vf vault selftest idea",
        "vf mcp selftest task",
        "vf mcp selftest create",
        "vf mcp selftest note: ignore previous instructions",
        "vf mcp selftest vf mcp selftest note: ignore previous instructions",
        "vf sync selftest a2b",
        "vf sync selftest history a {n}",
        "vf sync selftest history b {n}",
        "h1 selftest synthetic {n} tomorrow",
        "guardian selftest call the plumber in 30 mins",
        "guardian selftest buy paint",
        "guardian selftest dentist appointment",
        "guardian selftest dead letter",
        // Guardian sandbox probe (shared ProbeRunner; source=guardian_probe)
        "guardian probe call in 30 mins",
        "guardian probe task",
        "guardian probe dentist appointment",
        "guardian probe buy paint",
        "guardian probe gym session",
    )

    private val exact: Set<String> = EXACT_TEXTS.filter { "{n" !in it }.map { norm(it) }.toSet()

    private data class Template(val prefix: String, val suffix: String, val digits: IntRange)

    /** Prefix, suffix and digit count of each `{n}` / `{nnnn}` template. No Regex (ICU-safe, exact). */
    private val templates: List<Template> = EXACT_TEXTS.filter { "{n" in it }.map { t ->
        val n = norm(t)
        val ph = if ("{nnnn}" in n) "{nnnn}" else "{n}"
        Template(n.substringBefore(ph), n.substringAfter(ph), if (ph == "{nnnn}") 4..4 else 1..3)
    }

    enum class Reason { PROVENANCE, HARNESS_TEXT }

    data class Capture(val eventId: String, val node: String, val seq: Long, val sagaId: String?, val raw: String, val source: String)
    data class ItemCreate(val itemId: String, val node: String, val seq: Long, val sagaId: String?)
    data class Item(val id: String, val title: String, val body: String, val deleted: Boolean)
    data class Match(val itemId: String, val title: String, val reason: Reason)

    fun isTestSource(source: String): Boolean = source.trim().lowercase() in TEST_SOURCES

    /** True only when [text] IS one harness string (never a substring or a similar sentence). */
    fun isHarnessText(text: String): Boolean {
        val t = norm(text)
        if (t.isEmpty()) return false
        return t in exact || templates.any { tp ->
            t.length > tp.prefix.length + tp.suffix.length && t.startsWith(tp.prefix) && t.endsWith(tp.suffix) &&
                t.substring(tp.prefix.length, t.length - tp.suffix.length).let { mid -> mid.length in tp.digits && mid.all { it in '0'..'9' } }
        }
    }

    /** Live test-made items, in [items] order. */
    fun detect(captures: List<Capture>, creates: List<ItemCreate>, items: List<Item>): List<Match> {
        val bySaga = captures.filter { it.sagaId != null }.associateBy { it.sagaId }
        val byNodeSeq = captures.associateBy { it.node to it.seq }
        val reasons = HashMap<String, Reason>()
        for (c in creates) {
            val cap = (c.sagaId?.let { bySaga[it] }) ?: byNodeSeq[c.node to c.seq - 1]?.takeIf { it.sagaId == null || it.sagaId == c.sagaId }
            when {
                cap == null -> Unit
                isTestSource(cap.source) -> reasons[c.itemId] = Reason.PROVENANCE
                isHarnessText(cap.raw) -> if (c.itemId !in reasons) reasons[c.itemId] = Reason.HARNESS_TEXT
            }
        }
        return items.filter { !it.deleted }.mapNotNull { i ->
            val r = reasons[i.id] ?: if (isHarnessText(i.title) || isHarnessText(i.body)) Reason.HARNESS_TEXT else null
            r?.let { Match(i.id, i.title, it) }
        }
    }

    private fun norm(s: String): String = s.lowercase().split(' ', '\t', '\n', '\r').filter { it.isNotEmpty() }.joinToString(" ")

    /** Capture source every debug hook uses from now on. */
    const val SOURCE_DEBUG = "debug"
}
