package com.vaultflow.shared.retrieval

import com.vaultflow.shared.events.GoalSnapshot
import com.vaultflow.shared.events.ItemSnapshot
import com.vaultflow.shared.events.ProjectSnapshot
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.GoalsCommand

/**
 * Slice 9a retrieval quality eval (BUILD_PLAN "hybrid retrieval returns expected ranked items on a
 * synthetic corpus"). ALL DATA IS SYNTHETIC. 60 items, 3 goals, 6 projects, 36 labelled queries in
 * three groups: KEYWORD (shares words with the target), PARAPHRASE (no shared stem: only vectors can
 * find it) and LINKED (names a project / goal: the target is linked, not worded). Used by
 * `RetrievalQualityTest` (fake embedder, NOT a quality number) and `--selftest --phase vault`
 * (real EmbeddingGemma: the reported numbers).
 */
object RetrievalEval {
    data class Query(val text: String, val group: String, val relevant: Set<String>)

    data class Metrics(val queries: Int, val recallAt8: Double, val mrr: Double, val byGroup: Map<String, Pair<Double, Double>>) {
        fun line(label: String): String = buildString {
            append("$label recall@8=${fmt(recallAt8)} mrr=${fmt(mrr)} n=$queries")
            for ((g, m) in byGroup) append(" $g=${fmt(m.first)}/${fmt(m.second)}")
        }
    }

    const val GROUP_KEYWORD = "keyword"
    const val GROUP_PARAPHRASE = "paraphrase"
    const val GROUP_LINKED = "linked"

    private class P(val id: String, val title: String, val goal: String?, val area: String)

    private val goals = listOf(
        "g-health" to "Get fit this year",
        "g-career" to "Grow at work",
        "g-home" to "Make the flat comfortable",
    )

    private val projects = listOf(
        P("p-atlas", "Atlas migration", "g-career", "work"),
        P("p-review", "Quarterly review", "g-career", "work"),
        P("p-kitchen", "Kitchen renovation", "g-home", "home"),
        P("p-marathon", "Half marathon training", "g-health", "health"),
        P("p-spanish", "Spanish course", null, "learning"),
        P("p-goa", "Goa trip", null, "personal"),
    )

    /** id, kind, title, body, area, project. */
    private val items: List<List<String?>> = listOf(
        listOf("e01", "task", "Move the billing tables to the new cluster", "", "work", "p-atlas"),
        listOf("e02", "task", "Write rollback steps for the cutover weekend", "", "work", "p-atlas"),
        listOf("e03", "task", "Benchmark read latency on staging", "", "work", "p-atlas"),
        listOf("e04", "note", "Cluster credentials rotate every 30 days", "ask ops for the vault path", "work", "p-atlas"),
        listOf("e05", "task", "Prepare slides with revenue numbers", "", "work", "p-review"),
        listOf("e06", "task", "Collect feedback from the three team leads", "", "work", "p-review"),
        listOf("e07", "task", "Book the large conference room for Thursday", "", "work", "p-review"),
        listOf("e08", "task", "Fix the flaky login test", "fails one run in ten on CI", "work", null),
        listOf("e09", "task", "Reply to the recruiter email", "", "work", null),
        listOf("e10", "note", "Idea: weekly demo hour for the whole team", "", "work", null),
        listOf("e11", "task", "Get three quotes for modular cabinets", "", "home", "p-kitchen"),
        listOf("e12", "task", "Choose tiles for the backsplash", "", "home", "p-kitchen"),
        listOf("e13", "task", "Call the electrician about extra sockets near the counter", "", "home", "p-kitchen"),
        listOf("e14", "note", "Plumber said the sink pipe must move 20 cm left", "", "home", "p-kitchen"),
        listOf("e15", "task", "Fix the leaking bathroom tap", "", "home", null),
        listOf("e16", "task", "Buy groceries for the week", "milk, rice, lentils, spinach", "home", null),
        listOf("e17", "task", "Water the balcony plants", "", "home", null),
        listOf("e18", "task", "Pay the electricity bill", "", "money", null),
        listOf("e19", "task", "File the income tax return", "collect form 16 first", "money", null),
        listOf("e20", "note", "Emergency fund target is six months of expenses", "", "money", null),
        listOf("e21", "task", "Cancel the unused streaming subscription", "", "money", null),
        listOf("e22", "task", "Renew the car insurance policy", "", "money", null),
        listOf("e23", "task", "Run 8 km easy on Saturday", "", "health", "p-marathon"),
        listOf("e24", "task", "Buy new running shoes", "", "health", "p-marathon"),
        listOf("e25", "note", "Long run pace should stay conversational", "", "health", "p-marathon"),
        listOf("e26", "task", "Book a dentist appointment", "", "health", null),
        listOf("e27", "task", "Pick up the prescription from the pharmacy", "", "health", null),
        listOf("e28", "note", "Coffee after 4pm ruins my sleep", "", "health", null),
        listOf("e29", "task", "Schedule the annual blood test", "", "health", null),
        listOf("e30", "task", "Finish unit 3 vocabulary flashcards", "", "learning", "p-spanish"),
        listOf("e31", "task", "Watch the episode on past tense verbs", "", "learning", "p-spanish"),
        listOf("e32", "note", "Tutor sessions are on Tuesday evenings", "", "learning", "p-spanish"),
        listOf("e33", "task", "Read chapter 4 of the Kotlin book", "", "learning", null),
        listOf("e34", "task", "Solve two dynamic programming problems", "", "learning", null),
        listOf("e35", "task", "Book flights to Dabolim for December", "", "personal", "p-goa"),
        listOf("e36", "task", "Shortlist beach shacks near Palolem", "", "personal", "p-goa"),
        listOf("e37", "note", "Carry sunscreen and a dry bag", "", "personal", "p-goa"),
        listOf("e38", "task", "Renew the passport", "expires in March", "personal", null),
        listOf("e39", "task", "Get a haircut", "", "personal", null),
        listOf("e40", "task", "Back up the laptop to the external drive", "", "personal", null),
        listOf("e41", "task", "Call mom on Sunday", "", "social", null),
        listOf("e42", "task", "Buy a birthday gift for Arjun", "he likes dark chocolate", "social", null),
        listOf("e43", "task", "Plan dinner with college friends", "", "social", null),
        listOf("e44", "note", "Meera is vegetarian", "keep in mind for the dinner", "social", null),
        listOf("e45", "task", "Send the trip photos to the family group", "", "social", null),
        listOf("e46", "task", "Service the scooter", "brakes squeak", "personal", null),
        listOf("e47", "task", "Clean out the email inbox", "", "personal", null),
        listOf("e48", "note", "Wifi router password is on the sticker underneath", "", "home", null),
        listOf("e49", "task", "Donate old clothes", "", "home", null),
        listOf("e50", "task", "Defrost the freezer", "", "home", null),
        listOf("e51", "task", "Update the resume with the Atlas results", "", "work", null),
        listOf("e52", "task", "Review the pull request for search ranking", "", "work", null),
        listOf("e53", "note", "Thought: standing desk might help the back pain", "", "health", null),
        listOf("e54", "task", "Order a yoga mat", "", "health", null),
        listOf("e55", "task", "Compare health insurance plans", "", "money", null),
        listOf("e56", "task", "Split the dinner bill with friends", "", "money", null),
        listOf("e57", "task", "Return the library book", "", "learning", null),
        listOf("e58", "task", "Charge the power bank before the trip", "", "personal", null),
        listOf("e59", "note", "Favourite tea shop closes on Mondays", "", "personal", null),
        listOf("e60", "task", "Fix the squeaky bedroom door hinge", "", "home", null),
    )

    val queries: List<Query> = listOf(
        // KEYWORD: shares at least one word stem with the target.
        Query("electricity bill", GROUP_KEYWORD, setOf("e18")),
        Query("passport", GROUP_KEYWORD, setOf("e38")),
        Query("dentist", GROUP_KEYWORD, setOf("e26")),
        Query("running shoes", GROUP_KEYWORD, setOf("e24")),
        Query("flaky login test", GROUP_KEYWORD, setOf("e08")),
        Query("tiles backsplash", GROUP_KEYWORD, setOf("e12")),
        Query("income tax", GROUP_KEYWORD, setOf("e19")),
        Query("birthday gift", GROUP_KEYWORD, setOf("e42")),
        Query("router password", GROUP_KEYWORD, setOf("e48")),
        Query("streaming subscription", GROUP_KEYWORD, setOf("e21")),
        Query("flashcards", GROUP_KEYWORD, setOf("e30")),
        Query("scooter brakes", GROUP_KEYWORD, setOf("e46")),
        // PARAPHRASE: no shared stem with the target (only meaning).
        Query("tooth check up", GROUP_PARAPHRASE, setOf("e26")),
        Query("power usage payment", GROUP_PARAPHRASE, setOf("e18")),
        Query("travel document expiry", GROUP_PARAPHRASE, setOf("e38")),
        Query("trainers for jogging", GROUP_PARAPHRASE, setOf("e24")),
        Query("medicine from the chemist", GROUP_PARAPHRASE, setOf("e27")),
        Query("caffeine and insomnia", GROUP_PARAPHRASE, setOf("e28")),
        Query("present for a friend", GROUP_PARAPHRASE, setOf("e42")),
        Query("dripping faucet", GROUP_PARAPHRASE, setOf("e15")),
        Query("food shopping", GROUP_PARAPHRASE, setOf("e16")),
        Query("save files to a disk", GROUP_PARAPHRASE, setOf("e40")),
        Query("phone my mother", GROUP_PARAPHRASE, setOf("e41")),
        Query("savings safety net", GROUP_PARAPHRASE, setOf("e20")),
        // LINKED: names a project / goal; targets are linked through it.
        Query("atlas migration", GROUP_LINKED, setOf("e01", "e02", "e03", "e04")),
        Query("kitchen renovation", GROUP_LINKED, setOf("e11", "e12", "e13", "e14")),
        Query("half marathon", GROUP_LINKED, setOf("e23", "e24", "e25")),
        Query("spanish course", GROUP_LINKED, setOf("e30", "e31", "e32")),
        Query("goa trip", GROUP_LINKED, setOf("e35", "e36", "e37")),
        Query("quarterly review", GROUP_LINKED, setOf("e05", "e06", "e07")),
        Query("get fit", GROUP_LINKED, setOf("e23", "e24", "e25")),
        Query("make the flat comfortable", GROUP_LINKED, setOf("e11", "e12", "e13", "e14")),
        Query("cutover rollback", GROUP_LINKED, setOf("e02", "e01", "e03")),
        Query("cabinet quotes", GROUP_LINKED, setOf("e11", "e12", "e13")),
        Query("beach shacks", GROUP_LINKED, setOf("e36", "e35", "e37")),
        Query("vocabulary", GROUP_LINKED, setOf("e30", "e31", "e32")),
    )

    val itemCount: Int get() = items.size

    /** Appends the corpus through the real EventStore (USER caps, one batch). Ids are fixed (`e01`..). */
    suspend fun seed(store: EventStore) {
        val cmds = mutableListOf<Command>()
        for ((id, title) in goals) cmds += GoalsCommand.CreateGoal(Id(id), GoalSnapshot(title = title, area = ""))
        for (p in projects) cmds += GoalsCommand.CreateProject(Id(p.id), ProjectSnapshot(title = p.title, goalId = p.goal, area = p.area))
        for (r in items) {
            cmds += Command.CreateItem(
                Id(r[0]!!),
                ItemSnapshot(kind = r[1]!!, title = r[2]!!, body = r[3]!!, area = r[4], projectId = r[5]),
                listOf(CapSource.USER),
            )
        }
        store.append(cmds, Actor.USER)
    }

    /** recall@8 (share of relevant ids in the top 8, averaged) and MRR (first relevant hit). */
    suspend fun evaluate(search: suspend (String) -> List<String>): Metrics {
        val per = queries.map { q ->
            val top = search(q.text).take(8)
            val recall = q.relevant.count { it in top }.toDouble() / q.relevant.size
            val rank = top.indexOfFirst { it in q.relevant }
            Triple(q.group, recall, if (rank < 0) 0.0 else 1.0 / (rank + 1))
        }
        val byGroup = per.groupBy { it.first }.mapValues { (_, v) -> v.map { it.second }.average() to v.map { it.third }.average() }
        return Metrics(per.size, per.map { it.second }.average(), per.map { it.third }.average(), byGroup)
    }

    private fun fmt(d: Double): String = ((d * 1000).toLong() / 1000.0).toString()
}
