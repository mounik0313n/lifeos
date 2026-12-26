package com.vaultflow.desk.sync

import com.vaultflow.shared.brain.BrainWiring
import com.vaultflow.shared.brain.LlmPlanner
import com.vaultflow.shared.brain.UnconfiguredPlanner
import com.vaultflow.shared.brain.UnconfiguredReader
import com.vaultflow.shared.brain.llm.LlmExecutor
import com.vaultflow.shared.brain.llm.LlmRequest
import com.vaultflow.shared.brain.llm.LlmResult
import com.vaultflow.shared.events.ItemSnapshot
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.store.AskRelayService
import com.vaultflow.shared.store.Command
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking

/**
 * `--selftest --profile <temp> --phase askrelay` (Ask relay, proposed 2026-12-26): a REAL two-process round trip.
 * This process plays the PHONE (no local planner; `relayToPeer` wiring, exactly like `PhoneBrainControl.wiring()`);
 * the child JVM (`--phase askrelay-peer`) plays DESK with the real LlmPlanner over a scripted executor (the fake sits
 * at the true LLM boundary only) + the real Interpreter / Gates / EventStore. Both on temp profiles, real SQLCipher
 * DBs, real Noise/TCP sync on 127.0.0.1 and the real trigger loop. Checks: ask → `ask.requested` → sync → Desk runs
 * it once → CREATE auto-committed, archive QUEUED (never committed) → `ask.answered` + action + item sync back → the
 * phone thread shows the reply and the phone has the approval card. Prints ids-free counts / timings / codes only.
 */
internal object AskRelaySelfTest {
    private const val P = "PEER_"
    private const val MILK_ID = "sbx-relay-milk"
    private const val REQUEST = "add call plumber and archive milk"
    private const val PLAN =
        """{"steps":[{"id":"s1","tool":"create_item","args":{"kind":"task","title":"Call plumber"}},""" +
            """{"id":"s2","tool":"archive_item","args":{"id":"$MILK_ID"}}],"reply":"Added the plumber call; archiving milk needs your OK."}"""

    /** Scripted LLM boundary: always the same plan; counts calls so the parent can check "answered once". */
    private class ScriptedExecutor(private val text: String) : LlmExecutor {
        val calls = AtomicInteger()
        override val modelName: String = "selftest-scripted"
        override suspend fun generate(request: LlmRequest): LlmResult {
            calls.incrementAndGet()
            return LlmResult.Success(text, promptTokens = 10, completionTokens = 10, latencyMs = 1)
        }
    }

    fun runParent(profileDir: File): Int = runBlocking {
        val dirA = File(profileDir, "relay-phone").apply { deleteRecursively(); mkdirs() }
        val dirB = File(profileDir, "relay-desk").apply { deleteRecursively(); mkdirs() }
        val java = ProcessHandle.current().info().command().orElse(File(System.getProperty("java.home"), "bin/java").path)
        val proc = ProcessBuilder(
            java, "-cp", System.getProperty("java.class.path"), "com.vaultflow.desk.MainKt",
            "--selftest", "--phase", "askrelay-peer", "--profile", dirB.absolutePath,
        ).redirectErrorStream(true).start()
        val lines = LinkedBlockingQueue<String>()
        Thread({
            BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8)).forEachLine { if (it.startsWith(P)) lines.put(it) }
        }, "vf-askrelay-selftest-peer-out").apply { isDaemon = true }.start()
        val toPeer = OutputStreamWriter(proc.outputStream, Charsets.UTF_8)
        fun send(cmd: String) {
            toPeer.write(cmd + "\n")
            toPeer.flush()
        }
        fun expect(prefix: String, timeoutMs: Long): List<String> {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (true) {
                val left = deadline - System.currentTimeMillis()
                val l = lines.poll(left.coerceAtLeast(1), TimeUnit.MILLISECONDS) ?: error("timeout waiting for $prefix")
                if (l.startsWith(prefix)) return l.removePrefix(prefix).trim().split(" ")
                if (l.startsWith("${P}FAIL")) error("peer failed: ${l.take(120)}")
            }
        }

        val phone = DeskSyncNode(dirA, brain = BrainWiring(UnconfiguredPlanner(), UnconfiguredReader(), relayToPeer = true))
        val results = linkedMapOf<String, String>()
        var ok = false
        try {
            phone.start()
            expect("${P}READY", 90_000)
            send("OFFER")
            val code = expect("${P}OFFER", 20_000).joinToString(" ")
            check(phone.sync.pairWithCode(code).isSuccess) { "pairing failed" }
            send("PEERS")
            check(expect("${P}PEERS", 10_000)[0] == "1") { "desk did not pin the phone" }

            val store = phone.runtime.awaitReady().eventStore
            store.append(listOf(Command.CreateItem(Id(MILK_ID), ItemSnapshot("task", "Buy milk"), listOf(CapSource.USER))), Actor.USER)
            var t = System.nanoTime()
            val res = phone.runtime.runAgentRequest(REQUEST)
            check(res.outcome == AskRelayService.OUTCOME_RELAYED) { "phone did not relay: ${res.outcome}" }
            val db = phone.db()
            check(db.brainQueries.selectRecentAgentRuns(10).executeAsList().isEmpty()) { "phone ran a planner" }
            phone.runtime.refreshStateAwait()
            results["phone_pending"] = phone.runtime.uiState.value.ask.relay.firstOrNull()?.status ?: "none"

            val row = waitUntil(90_000) {
                db.askRelayQueries.selectAskRequestById(res.runId.value).executeAsOneOrNull()?.takeIf { it.status != "pending" }
            } ?: error("no answer from desk")
            results["round_trip_ms"] = ms(t)
            results["outcome"] = row.outcome ?: "null"
            check(row.outcome == "queued") { "unexpected outcome ${row.outcome}" }
            check(!row.reply.isNullOrBlank() && row.run_id != null) { "answer without reply / run" }

            t = System.nanoTime()
            val cards = waitUntil(30_000) {
                phone.runtime.refreshStateAwait()
                phone.runtime.uiState.value.ask.approvals.takeIf { it.isNotEmpty() }
            } ?: error("no approval card on the phone")
            results["approval_ms"] = ms(t)
            check(cards.single().tool == "archive_item") { "card tool ${cards.single().tool}" }
            val items = db.vaultFlowQueries.selectActiveItems().executeAsList()
            check(items.any { it.title == "Call plumber" }) { "auto-created item did not sync back" }
            check(items.any { it.id == MILK_ID }) { "archive was committed without approval" }
            check(waitUntil(10_000) { db.brainQueries.selectAgentRunById(row.run_id!!).executeAsOneOrNull() } != null) { "desk run not synced" }
            val thread = phone.runtime.uiState.value.ask.relay
            results["thread"] = "${thread.size}:${thread.firstOrNull()?.status}"
            check(thread.firstOrNull()?.status == "answered") { "thread not answered" }

            delay(5_000) // a few Desk poll cycles + syncs: the same ask must never run twice
            send("RUNS")
            val runs = expect("${P}RUNS", 10_000)
            results["desk_planner_calls"] = runs[0]
            results["desk_answers"] = runs[1]
            check(runs[0] == "1" && runs[1] == "1") { "desk answered more than once" }
            ok = true
        } catch (e: Exception) {
            results["error"] = "${e::class.simpleName}: ${e.message}".take(160)
        } finally {
            runCatching { send("QUIT") }
            if (!proc.waitFor(20, TimeUnit.SECONDS)) proc.destroyForcibly()
            phone.close()
        }
        val summary = results.entries.joinToString(" ") { "${it.key}=${it.value}" }
        println("DESK_SELFTEST_ASKRELAY=${if (ok) "PASS" else "FAIL"} mode=two-process loopback=127.0.0.1 $summary peer_exit=${runCatching { proc.exitValue() }.getOrDefault(-1)}")
        if (ok) 0 else 1
    }

    /** DESK: real LlmPlanner over a scripted executor + real gates; answers relayed asks via `startAskRelay`. */
    fun runPeer(profileDir: File): Int = runBlocking {
        val exec = ScriptedExecutor(PLAN)
        val desk = DeskSyncNode(profileDir, brain = BrainWiring(LlmPlanner(exec, { System.currentTimeMillis() }), UnconfiguredReader()))
        try {
            desk.start()
            desk.runtime.startAskRelay(pollMs = 1_000)
            println("${P}READY ${desk.nodeId.take(4)}")
            val input = BufferedReader(InputStreamReader(System.`in`, Charsets.UTF_8))
            while (true) {
                val line = input.readLine() ?: break
                when (line.trim().split(" ")[0]) {
                    "OFFER" -> println("${P}OFFER ${checkNotNull(desk.sync.createPairingOffer()).code}")
                    "PEERS" -> {
                        desk.sync.refresh()
                        println("${P}PEERS ${desk.sync.state.value.peers.size}")
                    }
                    "RUNS" -> {
                        val answers = desk.runtime.awaitReady().eventStore.readAllRawEvents().count { it.type == "ask.answered" }
                        println("${P}RUNS ${exec.calls.get()} $answers")
                    }
                    "QUIT" -> break
                }
            }
            0
        } catch (e: Exception) {
            println("${P}FAIL ${e::class.simpleName}")
            1
        } finally {
            desk.close()
        }
    }

    private suspend fun <T> waitUntil(timeoutMs: Long, probe: suspend () -> T?): T? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            probe()?.let { return it }
            delay(200)
        }
        return probe()
    }

    private fun ms(startNanos: Long) = "%.0f".format((System.nanoTime() - startNanos) / 1e6)
}
