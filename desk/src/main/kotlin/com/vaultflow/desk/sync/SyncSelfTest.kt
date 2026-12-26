package com.vaultflow.desk.sync

import com.vaultflow.shared.store.PlanEditResult
import com.vaultflow.shared.sync.SyncConflictDetector
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking

/**
 * `--selftest --profile <temp> --phase sync` (Slice 7b): a REAL two-process test. This process is Desk A;
 * it launches a second JVM (same classpath) as Desk B (`--phase sync-peer`), driven over stdin/stdout.
 * Both use temp profiles, real SQLCipher DBs, real Noise/TCP listeners in loopback mode (127.0.0.1, so
 * no firewall prompt), real pairing by text code and the real trigger loop (5 s write debounce).
 * Prints counts/timings only; the pairing code travels only over the child's stdout pipe, never printed.
 */
internal object SyncSelfTest {
    private const val P = "PEER_"

    fun runParent(profileDir: File): Int = runBlocking {
        val dirA = File(profileDir, "sync-a").apply { deleteRecursively(); mkdirs() }
        val dirB = File(profileDir, "sync-b").apply { deleteRecursively(); mkdirs() }
        val java = ProcessHandle.current().info().command().orElse(File(System.getProperty("java.home"), "bin/java").path)
        val proc = ProcessBuilder(
            java, "-cp", System.getProperty("java.class.path"), "com.vaultflow.desk.MainKt",
            "--selftest", "--phase", "sync-peer", "--profile", dirB.absolutePath,
        ).redirectErrorStream(true).start()
        val lines = LinkedBlockingQueue<String>()
        Thread({
            BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8)).forEachLine { if (it.startsWith(P)) lines.put(it) }
        }, "vf-sync-selftest-peer-out").apply { isDaemon = true }.start()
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

        val a = DeskSyncNode(dirA)
        val results = linkedMapOf<String, String>()
        var ok = false
        try {
            a.start()
            val ready = expect("${P}READY", 90_000)
            val bNode = ready[0]
            // Full history (bug 3, 2026-12-26): both sides hold events from BEFORE pairing; a newly paired
            // device must exchange the whole log both ways, not only what is written after pairing.
            repeat(HISTORY_A) { a.runtime.submitCapture("vf sync selftest history a $it", source = "desk_selftest") }
            a.runtime.flushPending()
            send("SEED $HISTORY_B")
            val eB = expect("${P}SEEDED", 20_000)[0].toInt()
            val eA = events(a)
            send("OFFER")
            val code = expect("${P}OFFER", 20_000).joinToString(" ")
            var t = System.nanoTime()
            check(a.sync.pairWithCode(code).isSuccess) { "pairing failed" }
            results["pair_ms"] = ms(t)
            send("PEERS")
            check(expect("${P}PEERS", 10_000)[0] == "1") { "B did not pin A" }
            t = System.nanoTime()
            send("WAIT_EVENTS 40000 ${eA + eB}")
            expect("${P}EVENTS", 45_000)
            waitUntil(40_000) { events(a).takeIf { it >= eA + eB } } ?: error("A has ${events(a)} of ${eA + eB} events after pairing")
            results["history"] = "${eA}+${eB}"
            results["history_ms"] = ms(t)

            val title = "vf sync selftest a2b"
            t = System.nanoTime()
            val itemId = a.runtime.submitCapture(title, source = "desk_selftest").itemId.value
            a.runtime.flushPending()
            send("WAIT_TITLE 40000 $title")
            check(expect("${P}ITEM", 45_000)[0] == itemId) { "B has a different item" }
            results["a_to_b_ms"] = ms(t)

            t = System.nanoTime()
            send("EDIT $itemId 3")
            expect("${P}EDITED", 10_000)
            waitUntil(40_000) { priority(a, itemId) == 3L } ?: error("B -> A edit did not arrive")
            results["b_to_a_ms"] = ms(t)

            // Concurrent conflicting edit: B sets 1, A sets 2 before either syncs (both debounce 5 s).
            t = System.nanoTime()
            send("EDIT $itemId 1")
            expect("${P}EDITED", 10_000)
            val ra = a.runtime.editTask(itemId, 2, null, "", "", null)
            check(ra is PlanEditResult.Applied) { "A edit: $ra" }
            send("WAIT_CONFLICT 40000 $itemId")
            val peerConflict = expect("${P}CONFLICT", 45_000)
            val noteA = waitUntil(40_000) {
                a.db().syncQueries.selectActiveWarningsByKind(SyncConflictDetector.WARN_SYNC_CONFLICT).executeAsList()
                    .firstOrNull { it.scope == "item:$itemId:priority" }?.message_code
            } ?: error("no conflict note on A")
            val converged = waitUntil(20_000) { priority(a, itemId)?.takeIf { it.toString() == peerConflict[1] } }
            results["conflict_ms"] = ms(t)
            results["conflict_a"] = noteA
            results["conflict_b"] = peerConflict[0]
            results["lww_priority"] = "${converged ?: "DIVERGED"}"
            check(converged != null) { "priority diverged: A=${priority(a, itemId)} B=${peerConflict[1]}" }

            send("UNPAIR ${a.nodeId}")
            expect("${P}UNPAIRED", 10_000)
            t = System.nanoTime()
            val after = a.runtime.syncNow("selftest_after_unpair")
            results["unpair_refused"] = (!after.ok).toString()
            results["refused_ms"] = ms(t)
            check(!after.ok) { "B still accepted A after Unpair" }

            // 6-digit pairing (owner decision 2026-12-26) re-pairs the same two Desks over the live listener:
            // Noise XX + commitment + numeric comparison; B's window auto-confirms (selftest flag only).
            send("SAS_OPEN")
            val bAddr = expect("${P}SAS_OPEN", 10_000)[0]
            t = System.nanoTime()
            var shownLen = 0
            val sas = a.sync.pairWithAddress(bAddr) { prompt ->
                shownLen = prompt.digits.count(Char::isDigit)
                true
            }
            check(sas.isSuccess) { "6-digit pairing failed: ${sas.exceptionOrNull()?.message}" }
            check(shownLen == 6) { "SAS digits_len=$shownLen" }
            send("PEERS")
            check(expect("${P}PEERS", 10_000)[0] == "1") { "B did not pin A after 6-digit pairing" }
            val resumed = a.runtime.syncNow("selftest_after_sas")
            check(resumed.ok) { "sync after 6-digit pairing failed" }
            results["sas_pair_ms"] = ms(t)
            results["sas_digits_len"] = "$shownLen"
            results["peer"] = bNode.take(4) + "..."
            ok = true
        } catch (e: Exception) {
            results["error"] = "${e::class.simpleName}: ${e.message}".take(160)
        } finally {
            runCatching { send("QUIT") }
            if (!proc.waitFor(20, TimeUnit.SECONDS)) proc.destroyForcibly()
            a.close()
        }
        val summary = results.entries.joinToString(" ") { "${it.key}=${it.value}" }
        println("DESK_SELFTEST_SYNC=${if (ok) "PASS" else "FAIL"} mode=two-process loopback=127.0.0.1 $summary peer_exit=${runCatching { proc.exitValue() }.getOrDefault(-1)}")
        if (ok) 0 else 1
    }

    /** Desk B: same wiring, driven by line commands on stdin; replies `PEER_*` lines on stdout. */
    fun runPeer(profileDir: File): Int = runBlocking {
        // Selftest-only: B answers Match by itself in 6-digit pairing (never set in a normal run).
        val b = DeskSyncNode(profileDir, autoConfirmSas = true)
        try {
            b.start()
            println("${P}READY ${b.nodeId} ${b.sync.state.value.listening}")
            val input = BufferedReader(InputStreamReader(System.`in`, Charsets.UTF_8))
            while (true) {
                val line = input.readLine() ?: break
                val parts = line.trim().split(" ")
                when (parts[0]) {
                    "OFFER" -> println("${P}OFFER ${checkNotNull(b.sync.createPairingOffer()).code}")
                    "SEED" -> {
                        repeat(parts[1].toInt()) { b.runtime.submitCapture("vf sync selftest history b $it", source = "desk_selftest") }
                        b.runtime.flushPending()
                        println("${P}SEEDED ${events(b)}")
                    }
                    "WAIT_EVENTS" -> {
                        val n = waitUntil(parts[1].toLong()) { events(b).takeIf { it >= parts[2].toInt() } }
                        println(if (n != null) "${P}EVENTS $n" else "${P}FAIL events ${events(b)} of ${parts[2]}")
                    }
                    "SAS_OPEN" -> {
                        check(b.sync.openPairWindow())
                        println("${P}SAS_OPEN ${b.sync.state.value.listening}")
                    }
                    "PEERS" -> {
                        b.sync.refresh()
                        println("${P}PEERS ${b.sync.state.value.peers.size}")
                    }
                    "WAIT_TITLE" -> {
                        val title = parts.drop(2).joinToString(" ")
                        val id = waitUntil(parts[1].toLong()) {
                            b.db().vaultFlowQueries.selectActiveItems().executeAsList().firstOrNull { it.title == title }?.id
                        }
                        println(if (id != null) "${P}ITEM $id" else "${P}FAIL item timeout")
                    }
                    "EDIT" -> {
                        val r = b.runtime.editTask(parts[1], parts[2].toInt(), null, "", "", null)
                        println(if (r is PlanEditResult.Applied) "${P}EDITED" else "${P}FAIL edit $r")
                    }
                    "WAIT_CONFLICT" -> {
                        val itemId = parts[2]
                        val note = waitUntil(parts[1].toLong()) {
                            b.db().syncQueries.selectActiveWarningsByKind(SyncConflictDetector.WARN_SYNC_CONFLICT).executeAsList()
                                .firstOrNull { it.scope == "item:$itemId:priority" }?.message_code
                        }
                        delay(1_000) // let the other direction of the same session land
                        println(if (note != null) "${P}CONFLICT $note ${priority(b, itemId)}" else "${P}FAIL conflict timeout")
                    }
                    "UNPAIR" -> {
                        b.sync.unpair(parts[1])
                        println("${P}UNPAIRED")
                    }
                    "QUIT" -> break
                }
            }
            0
        } catch (e: Exception) {
            println("${P}FAIL ${e::class.simpleName}")
            1
        } finally {
            b.close()
        }
    }

    private const val HISTORY_A = 12
    private const val HISTORY_B = 3

    private suspend fun events(n: DeskSyncNode): Int = n.db().vaultFlowQueries.selectAllEventsOrderedByHlc().executeAsList().size

    private suspend fun priority(n: DeskSyncNode, itemId: String): Long? =
        n.db().vaultFlowQueries.selectItemById(itemId).executeAsOneOrNull()?.priority

    private suspend fun <T> waitUntil(timeoutMs: Long, probe: suspend () -> T?): T? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            probe()?.let { return it }
            delay(100)
        }
        return probe()
    }

    private fun ms(startNanos: Long) = "%.0f".format((System.nanoTime() - startNanos) / 1e6)
}
