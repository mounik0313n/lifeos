package com.vaultflow.shared

import com.vaultflow.shared.brain.embed.VectorMath
import com.vaultflow.shared.brain.reflex.HeadMetrics
import com.vaultflow.shared.brain.reflex.ReflexCalibration
import com.vaultflow.shared.brain.reflex.ReflexClassifier
import com.vaultflow.shared.brain.reflex.ReflexExample
import com.vaultflow.shared.brain.reflex.ReflexFeatures
import com.vaultflow.shared.brain.reflex.ReflexHeads
import com.vaultflow.shared.brain.reflex.ReflexLabelMiner
import com.vaultflow.shared.brain.reflex.ReflexSeedData
import com.vaultflow.shared.brain.reflex.ReflexTrainer
import com.vaultflow.shared.brain.reflex.SoftmaxModel
import com.vaultflow.shared.capture.CaptureHandler
import com.vaultflow.shared.events.ClarifyRequestedPayload
import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.events.FieldChange
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.store.ClarifyCommand
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.VaultFlowDatabase
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Slice 9a Reflex (ARCHITECTURE §13): features, LR+L2, calibration, thresholds, labels, capture integration. */
class ReflexTest {
    private var clock = 1_798_000_000_000L

    private fun store(db: VaultFlowDatabase) = EventStore(db, node = "phone01", clockNowMs = { clock })

    @Test
    fun seedSetIsSyntheticSizedAndCoversEveryClass() {
        val seeds = ReflexSeedData.parse()
        assertTrue(seeds.size in 280..340, "≈300 seed examples, got ${seeds.size}")
        for (c in ReflexHeads.CLASSES.getValue(ReflexHeads.KIND)) assertTrue(seeds.count { it.kind == c } >= 40, "kind $c")
        for (c in ReflexHeads.CLASSES.getValue(ReflexHeads.AREA)) assertTrue(seeds.count { it.area == c } >= 30, "area $c")
        assertTrue(seeds.count { it.urgent == "yes" } >= 40)
        assertEquals(seeds.size, seeds.map { it.text }.distinct().size, "no duplicate seed texts")
    }

    @Test
    fun hashedFeaturesAreDeterministicNormalisedAndContextAware() {
        val a = ReflexTrainer.features("Pay the rent", "app", clock)
        val b = ReflexTrainer.features("Pay the rent", "app", clock)
        assertTrue(a.contentEquals(b))
        assertEquals(ReflexFeatures.DIMS, a.size)
        val text = a.copyOf(ReflexFeatures.TEXT_DIMS)
        assertTrue(kotlin.math.abs(text.sumOf { it.toDouble() * it } - 1.0) < 1e-5)
        assertFalse(a.contentEquals(ReflexTrainer.features("Pay the rent", "widget", clock)), "source one-hot")
        assertFalse(a.contentEquals(ReflexTrainer.features("Pay the rent", "app", clock + 6 * 3_600_000L)), "hour")
        assertEquals(16, ReflexClassifier.xHash(a).length)
    }

    @Test
    fun softmaxTrainerIsDeterministicAndLearnsSeparableData() {
        val ex = (0 until 40).map { i ->
            val x = FloatArray(4)
            x[i % 2] = 1f
            x[2] = (i % 5) / 10f
            ReflexExample("k$i", x, i % 2)
        }
        val m1 = SoftmaxModel.train(listOf("a", "b"), 4, ex)
        val m2 = SoftmaxModel.train(listOf("a", "b"), 4, ex)
        assertTrue(m1.w.contentEquals(m2.w), "deterministic")
        val acc = ex.count { e -> m1.probs(e.x).let { p -> (if (p[0] > p[1]) 0 else 1) == e.label } }
        assertEquals(40, acc)
        // A complementary (negative) label pushes probability AWAY from that class.
        val x = floatArrayOf(1f, 0f, 0f, 0f)
        val neg = SoftmaxModel.train(listOf("a", "b"), 4, ex + List(30) { ReflexExample("n$it", x, 0, negative = true) })
        assertTrue(neg.probs(x)[0] < m1.probs(x)[0])
    }

    @Test
    fun thresholdIsSmallestPWithTargetPrecisionAndSupport() {
        // Sorted by p: 0.99 ✓, 0.95 ✓, 0.9 ✓, 0.85 ✓, 0.8 ✓, 0.7 ✗, 0.6 ✓, 0.5 ✗, 0.4 ✗
        val preds = listOf(0.99 to true, 0.95 to true, 0.9 to true, 0.85 to true, 0.8 to true, 0.7 to false, 0.6 to true, 0.5 to false, 0.4 to false)
        assertEquals(0.8, ReflexCalibration.smallestThreshold(preds, 0.95))
        assertEquals(0.5, ReflexCalibration.smallestThreshold(preds, 0.70), "8 ≥0.5 with 6 correct = 0.75")
        assertEquals(ReflexCalibration.NEVER, ReflexCalibration.smallestThreshold(preds.take(3), 0.95), "support < 5 → never")
        val cold = ReflexCalibration.thresholds(preds, userLabels = 0)
        assertEquals(ReflexCalibration.COLD_START_TAU_AUTO, cold.tauAuto, "cold start floor 0.97")
        assertEquals(0.5, cold.tauAsk)
        val warm = ReflexCalibration.thresholds(preds, userLabels = 200)
        assertEquals(ReflexCalibration.TAU_AUTO_FLOOR, warm.tauAuto, "never below the 0.95 floor")
        assertEquals(1.0, ReflexCalibration.precisionAt(preds, 0.8))
        assertEquals(5.0 / 9, ReflexCalibration.coverageAt(preds, 0.8))
    }

    @Test
    fun temperatureScalingPicksTheNllMinimum() {
        val ex = (0 until 50).map { i -> ReflexExample("v$i", floatArrayOf(1f), if (i < 35) 0 else 1) }
        // Over-confident model: logits (+5, 0) for every x → true rate 0.7.
        val m = SoftmaxModel(listOf("a", "b"), 1, doubleArrayOf(5.0, 0.0, 0.0, 0.0))
        val t = ReflexCalibration.fitTemperature(m, ex)
        val p = m.withTemperature(t).probs(floatArrayOf(1f))[0]
        assertTrue(t > 3.0, "T=$t")
        assertTrue(kotlin.math.abs(p - 0.7) < 0.03, "calibrated p=$p")
    }

    @Test
    fun trainAllOnSeedStoresThreeCalibratedHeadsDeterministically() = runBlockingTest {
        val db = createTestDatabase()
        val report = ReflexTrainer(db, { clock }).trainAll()
        assertEquals(listOf("kind", "area", "urgent"), report.heads.map { it.head })
        val rows = db.retrievalQueries.selectReflexHeadsForSpace(ReflexFeatures.HASH_SPACE).executeAsList()
        assertEquals(3, rows.size)
        for (r in report.heads) {
            val m = r.metrics
            println("REFLEX_EVAL head=${r.head} val=${m.validation} acc=${m.validationAccuracy} T=${m.temperature} tau_auto=${m.tauAuto} p@auto=${m.precisionAtAuto} cov@auto=${m.coverageAtAuto} tau_ask=${m.tauAsk} p@ask=${m.precisionAtAsk} cov@ask=${m.coverageAtAsk}")
            assertTrue(m.tauAuto >= ReflexCalibration.COLD_START_TAU_AUTO, "cold start τ_auto ≥ 0.97")
            assertTrue(m.tauAsk <= m.tauAuto)
            m.precisionAtAuto?.let { assertTrue(it >= 0.95, "precision at τ_auto ${r.head}=$it") }
            assertTrue(m.validation >= 40)
        }
        val kind = report.heads.first { it.head == "kind" }.metrics
        assertTrue(kind.validationAccuracy >= 0.7, "kind head learns the seed set: ${kind.validationAccuracy}")
        val db2 = createTestDatabase()
        ReflexTrainer(db2, { clock }).trainAll()
        val w1 = rows.associate { it.name to it.weights.toList() }
        val w2 = db2.retrievalQueries.selectReflexHeadsForSpace(ReflexFeatures.HASH_SPACE).executeAsList().associate { it.name to it.weights.toList() }
        assertEquals(w1, w2, "same seed + same log → same weights")
        val again = ReflexTrainer(db, { clock }).trainAll()
        assertEquals(listOf(2L, 2L, 2L), again.heads.map { it.version }, "versions increment")
        EventCodec.json.decodeFromString(HeadMetrics.serializer(), rows.first().metrics) // metrics JSON parses
    }

    /** Writes a head with zero weights and a fixed bias so p is known exactly (test control of the bands). */
    private fun forceHead(db: VaultFlowDatabase, head: String, bias: List<Double>, tauAuto: Double = 0.97, tauAsk: Double = 0.7) {
        val classes = ReflexHeads.CLASSES.getValue(head)
        val w = FloatArray(classes.size * (ReflexFeatures.DIMS + 1))
        for ((c, b) in bias.withIndex()) w[c * (ReflexFeatures.DIMS + 1) + ReflexFeatures.DIMS] = b.toFloat()
        db.retrievalQueries.upsertReflexHead(
            head, ReflexFeatures.HASH_SPACE, 7L, EventCodec.json.encodeToString(classes), VectorMath.encodeF32Le(w),
            1.0, tauAuto, tauAsk, "{}", clock,
        )
    }

    @Test
    fun captureAutoFilesAboveTauAutoWithReflexActorAndLogsNoText() = runBlockingTest {
        val db = createTestDatabase()
        forceHead(db, "kind", listOf(0.0, 9.0, 0.0)) // note ≈ 0.9998
        forceHead(db, "area", listOf(0.0, 0.0, 9.0, 0.0, 0.0, 0.0, 0.0)) // money
        forceHead(db, "urgent", listOf(0.0, 9.0)) // yes
        val s = store(db)
        val h = CaptureHandler(s, clockNowMs = { clock }, reflex = ReflexClassifier(db) { clock })
        val r = h.capture("secret salary figure 12345", source = "widget")
        assertEquals("note", r.kind)
        assertEquals("money", r.area)
        assertEquals(3, r.priority)
        assertEquals("reflex:kind+area+urgent@7", r.reflexActor)
        assertNull(r.clarifyCardId)
        val events = s.readAllRawEvents()
        assertEquals("user", events.first { it.type == "capture.received" }.actor, "the capture itself stays USER")
        assertEquals("reflex:kind+area+urgent@7", events.first { it.type == "item.created" }.actor)
        val row = db.vaultFlowQueries.selectItemById(r.itemId.value).executeAsOne()
        assertEquals("money", row.area)
        val log = db.retrievalQueries.selectRecentReflexLog(10).executeAsList()
        assertEquals(setOf("kind", "area", "urgent"), log.map { it.head }.toSet())
        assertTrue(log.all { it.decision == "auto" && it.x_hash.length == 16 && it.x_hash.all { c -> c in "0123456789abcdef" } })
        assertTrue(log.none { it.x_hash.contains("secret") || it.decision.contains("12345") })
        // The undo of the auto-filed item is the training signal (negative label for each applied head).
        s.append(listOf(Command.Undo(Id(events.first { it.type == "item.created" }.id))), Actor.USER)
        val labels = ReflexLabelMiner(db).mine()
        assertEquals(setOf("kind" to "note", "area" to "money", "urgent" to "yes"), labels.filter { it.negative }.map { it.head to it.label }.toSet())
    }

    @Test
    fun captureInAskBandCreatesOneClarifyCardAndBelowFallsBackToRules() = runBlockingTest {
        val db = createTestDatabase()
        forceHead(db, "kind", listOf(0.0, 0.0, 0.0)) // 1/3 each → fallback
        forceHead(db, "area", listOf(2.0, 0.5, 0.0, 0.0, 0.0, 0.0, 0.0), tauAsk = 0.5) // work ≈ 0.53 → ask
        forceHead(db, "urgent", listOf(0.0, 0.0))
        val s = store(db)
        val h = CaptureHandler(s, clockNowMs = { clock }, reflex = ReflexClassifier(db) { clock })
        val r = h.capture("look at the quarterly numbers", source = "app")
        assertEquals("task", r.kind, "kind below τ_ask → rule-based")
        assertNull(r.area)
        assertNull(r.reflexActor)
        val cardId = assertNotNull(r.clarifyCardId)
        val card = db.retrievalQueries.selectClarifyById(cardId.value).executeAsOne()
        assertEquals("area", card.head)
        assertEquals("open", card.status)
        val options = EventCodec.json.decodeFromString<List<String>>(card.options)
        assertEquals("work", options.first())
        assertTrue(options.size in 2..3)
        assertEquals(1, db.retrievalQueries.selectOpenClarifyCards().executeAsList().size)
        val ev = s.readAllRawEvents().first { it.type == ClarifyRequestedPayload.TYPE_NAME }
        assertEquals(r.captureId.value, ev.sagaId, "same atomic capture batch")
        val log = db.retrievalQueries.selectRecentReflexLog(10).executeAsList().associate { it.head to it.decision }
        assertEquals(mapOf("kind" to "fallback", "area" to "ask", "urgent" to "fallback"), log)
    }

    @Test
    fun explicitPrefixOverridesReflexKind() = runBlockingTest {
        val db = createTestDatabase()
        forceHead(db, "kind", listOf(9.0, 0.0, 0.0)) // task, confidently
        forceHead(db, "area", listOf(0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0))
        forceHead(db, "urgent", listOf(0.0, 0.0))
        val h = CaptureHandler(store(db), clockNowMs = { clock }, reflex = ReflexClassifier(db) { clock })
        val r = h.capture("note: the router password is on the sticker", source = "app")
        assertEquals("note", r.kind)
        assertNull(r.reflexActor)
        assertEquals("rule_override", db.retrievalQueries.selectRecentReflexLog(10).executeAsList().first { it.head == "kind" }.decision)
    }

    @Test
    fun captureWithoutTrainedHeadsIsRuleBased() = runBlockingTest {
        val db = createTestDatabase()
        val h = CaptureHandler(store(db), clockNowMs = { clock }, reflex = ReflexClassifier(db) { clock })
        val r = h.capture("buy milk", source = "app")
        assertEquals("task", r.kind)
        assertNull(r.reflexActor)
        assertEquals(0L, db.retrievalQueries.countReflexLog().executeAsOne())
    }

    @Test
    fun labelMinerUsesUserEditsClarifyAnswersAndSkipsUntrustedItems() = runBlockingTest {
        val db = createTestDatabase()
        val s = store(db)
        val h = CaptureHandler(s, clockNowMs = { clock })
        val a = h.capture("plan the offsite", source = "app")
        clock += 1000
        s.append(listOf(Command.UpdateItem(a.itemId, mapOf("area" to FieldChange(null, JsonPrimitive("work")), "priority" to FieldChange(JsonPrimitive(0), JsonPrimitive(3))))), Actor.USER)
        val b = h.capture("ocr text from a poster", source = "share", caps = listOf(CapSource.OCR))
        s.append(listOf(Command.UpdateItem(b.itemId, mapOf("area" to FieldChange(null, JsonPrimitive("home"))))), Actor.USER)
        val c = h.capture("think about a reading club", source = "app")
        s.append(listOf(ClarifyCommand.Request(Id("cc1"), c.itemId.value, "kind", "Is this a task, a note or a reminder?", listOf("note", "task"))), Actor.USER)
        clock += 1000
        s.append(
            listOf(
                ClarifyCommand.Resolve(Id("cc1"), c.itemId.value, "kind", "note"),
                Command.UpdateItem(c.itemId, mapOf("kind" to FieldChange(JsonPrimitive("task"), JsonPrimitive("note")))),
            ),
            Actor.USER,
        )
        // A non-user (skill) edit is not a label.
        s.append(listOf(Command.UpdateItem(a.itemId, mapOf("kind" to FieldChange(JsonPrimitive("task"), JsonPrimitive("note"))))), Actor.skill("general", "1"))
        val labels = ReflexLabelMiner(db).mine()
        val got = labels.map { Triple(it.itemId, it.head, it.label) }.toSet()
        assertEquals(
            setOf(Triple(a.itemId.value, "area", "work"), Triple(a.itemId.value, "urgent", "yes"), Triple(c.itemId.value, "kind", "note")),
            got,
        )
        assertTrue(labels.none { it.itemId == b.itemId.value }, "OCR item never trains")
        assertEquals("plan the offsite", labels.first { it.itemId == a.itemId.value }.text, "text = the capture's raw text")
        val report = ReflexTrainer(db, { clock }).trainAll()
        assertEquals(3, report.userLabels)
        assertEquals(1, report.heads.first { it.head == "area" }.metrics.userLabels)
    }

    @Test
    fun undoneThenRedoneReflexItemIsNotANegative() = runBlockingTest {
        val db = createTestDatabase()
        forceHead(db, "kind", listOf(9.0, 0.0, 0.0))
        forceHead(db, "area", listOf(0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0))
        forceHead(db, "urgent", listOf(0.0, 0.0))
        val s = store(db)
        CaptureHandler(s, clockNowMs = { clock }, reflex = ReflexClassifier(db) { clock }).capture("do the thing", "app")
        val created = s.readAllRawEvents().first { it.type == "item.created" }
        s.append(listOf(Command.Undo(Id(created.id))), Actor.USER)
        val undo = s.readAllRawEvents().first { it.undoOf == created.id }
        s.append(listOf(Command.Undo(Id(undo.id))), Actor.USER)
        assertTrue(ReflexLabelMiner(db).mine().none { it.negative })
    }

    @Test
    fun retrainingOnCorrectionsMovesThePrediction() = runBlockingTest {
        val db = createTestDatabase()
        val s = store(db)
        val trainer = ReflexTrainer(db, { clock })
        trainer.trainAll()
        val cls = ReflexClassifier(db) { clock }
        val text = "zorblat quarterly flux"
        val before = assertNotNull(cls.classify(text, "app", clock)).heads.getValue("area").ranked.toMap().getValue("health")
        val h = CaptureHandler(s, clockNowMs = { clock })
        repeat(12) { i ->
            val r = h.capture("$text $i", source = "app")
            clock += 1000
            s.append(listOf(Command.UpdateItem(r.itemId, mapOf("area" to FieldChange(null, JsonPrimitive("health"))))), Actor.USER)
        }
        trainer.trainAll()
        cls.reload()
        val after = assertNotNull(cls.classify(text, "app", clock)).heads.getValue("area").ranked.toMap().getValue("health")
        assertTrue(after > before + 0.2, "p(health) before=$before after=$after")
        assertNotEquals(before, after)
    }
}
