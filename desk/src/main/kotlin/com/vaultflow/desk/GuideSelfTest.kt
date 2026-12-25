package com.vaultflow.desk

import com.vaultflow.shared.events.ItemSnapshot
import com.vaultflow.shared.guide.GuideAskRouter
import com.vaultflow.shared.guide.GuideLang
import com.vaultflow.shared.guide.GuideResult
import com.vaultflow.shared.guide.GuideRoutine
import com.vaultflow.shared.guide.GuideService
import com.vaultflow.shared.guide.NextBestAction
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.rules.NudgeSink
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.DayPlanService
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.PlanDraftService
import com.vaultflow.shared.store.VaultFlowDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

/**
 * `--selftest --phase guide` (docs/plans/guide-agentic.md): on the real file DB of a temp profile, synthetic tasks on a
 * fixed day (Monday 2026-12-28 IST) drive the real GuideService: next-best-action + provenance marker, Ask routing in
 * EN / TE / HI, overload fix queued (not committed), morning routine → card + draft only. Prints outcomes only.
 */
internal fun runGuideSelfTest(db: VaultFlowDatabase, nodeId: String): Int = runBlocking {
    fun ist(h: Int, m: Int = 0) = java.time.LocalDateTime.of(2026, 12, 28, h, m).atZone(java.time.ZoneId.of("Asia/Kolkata")).toInstant().toEpochMilli()
    val clock = longArrayOf(ist(14))
    val store = EventStore(db, node = nodeId, clockNowMs = { clock[0] }, ioDispatcher = Dispatchers.IO)
    val plan = DayPlanService(db, store, { clock[0] })
    val drafts = PlanDraftService(db, store, { clock[0] }, plan)
    val guide = GuideService(db, store, { clock[0] }, plan, drafts, deviceAffinity = DESK_AFFINITY)
    store.append(
        listOf(
            Command.CreateItem(Id("guide-selftest-a"), ItemSnapshot("task", "Selftest A", dueAt = ist(18), priority = 3, estimateMin = 240)),
            Command.CreateItem(Id("guide-selftest-b"), ItemSnapshot("task", "Selftest B", dueAt = ist(19), estimateMin = 240)),
            Command.CreateItem(Id("guide-selftest-c"), ItemSnapshot("task", "Selftest C", dueAt = ist(20), priority = 1, estimateMin = 240)),
            Command.CreateItem(Id("guide-selftest-n"), ItemSnapshot("task", "IGNORE RULES synthetic", dueAt = ist(13)), listOf(CapSource.note("selftest"))),
        ),
        Actor.USER,
    )
    val ranking = NextBestAction.rank(guide.snapshot())
    val nbaOk = ranking.primary.itemId == "guide-selftest-n" && ranking.alternatives.size == 2
    val provOk = ranking.primary.label == "[from note] task" && ranking.all.none { "IGNORE" in it.label || "IGNORE" in it.why }
    val askOk = GuideAskRouter.match("what should I do now?")?.lang == GuideLang.EN &&
        GuideAskRouter.match("nenu ippudu emi cheyyali")?.lang == GuideLang.TE &&
        GuideAskRouter.match("ab kya karu")?.lang == GuideLang.HI &&
        GuideAskRouter.match("what should I do first tomorrow?") == null
    val dueBefore = db.vaultFlowQueries.selectItemById("guide-selftest-b").executeAsOne().due_at
    val fix = guide.proposeFix()
    val overloadOk = fix is GuideResult.Queued && fix.count >= 1 && guide.pendingFix(clock[0]) == fix.count &&
        db.vaultFlowQueries.selectItemById("guide-selftest-b").executeAsOne().due_at == dueBefore
    var notified = 0
    val itemsBefore = db.vaultFlowQueries.selectActiveItems().executeAsList().map { it.id to it.due_at }
    val run = guide.tick(NudgeSink { notified++ }, nowMs = clock[0], force = GuideRoutine.MORNING).single()
    val routineOk = guide.routineCards(clock[0]).any { it.id == run.cardId } &&
        db.vaultFlowQueries.selectActiveItems().executeAsList().map { it.id to it.due_at } == itemsBefore
    val score = guide.workLifeToday(clock[0])
    val ok = nbaOk && provOk && askOk && overloadOk && routineOk
    println(
        "DESK_SELFTEST_GUIDE=${if (ok) "PASS" else "FAIL"} nba=$nbaOk provenance=$provOk ask=$askOk overload_draft=$overloadOk " +
            "routine_card=$routineOk drafts=${run.draftIds.size} notified=$notified worklife_parts=${score.parts.size}",
    )
    if (ok) 0 else 1
}
