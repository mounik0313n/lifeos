package com.vaultflow.desk.sync

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Guard (Slice 7b, ARCHITECTURE §19): every listening socket in Desk + shared desktopMain/commonMain
 * main sources must be created with an EXPLICIT bind address. Forbidden: `ServerSocket()` /
 * `ServerSocket(port)` / `ServerSocket(port, backlog)` (wildcard), `InetSocketAddress(port)` (wildcard),
 * literal `0.0.0.0`, and NIO / HTTP server sockets (none are needed).
 */
class ListenerBindGuardTest {
    private val roots = listOf(
        "src/main/kotlin",
        "../shared/src/desktopMain/kotlin",
        "../shared/src/commonMain/kotlin",
    )

    @Test
    fun noServerSocketWithoutExplicitBindAddress() {
        val sources = roots.map(::File).filter { it.isDirectory }
        assertEquals(roots.size, sources.size, "guard roots must exist (cwd=${File(".").absolutePath})")
        val violations = sources.flatMap { root ->
            root.walkTopDown().filter { it.isFile && it.extension == "kt" }.flatMap { f ->
                ListenerBindGuard.violations(f.readText(Charsets.UTF_8)).map { "${f.path}: $it" }
            }.toList()
        }
        assertTrue(violations.isEmpty(), "listening sockets without explicit bind address:\n" + violations.joinToString("\n"))
        // The one real listener is found and accepted (the guard is not vacuous).
        val transport = File("../shared/src/desktopMain/kotlin/com/vaultflow/shared/sync/TcpSyncTransport.kt").readText()
        assertEquals(1, ListenerBindGuard.serverSocketCalls(transport).size)
    }

    @Test
    fun guardNegativeSelfTest() {
        val bad = listOf(
            "val s = ServerSocket(47811)",
            "val s = ServerSocket(port, 8)",
            "val s = ServerSocket()",
            "val s = ServerSocket(port, 8, null)",
            "val s = ServerSocket(port, 8, InetAddress.getByName(\"0.0.0.0\"))",
            "s.bind(InetSocketAddress(port))",
            "val c = ServerSocketChannel.open()",
            "val h = HttpServer.create(addr, 0)",
        )
        for (b in bad) assertTrue(ListenerBindGuard.violations(b).isNotEmpty(), "guard must flag: $b")
        assertTrue(ListenerBindGuard.violations("ServerSocket(port, 8, bindAddress)").isEmpty())
    }
}

internal object ListenerBindGuard {
    private val call = Regex("""\bServerSocket\s*\(""")

    fun serverSocketCalls(src: String): List<String> = call.findAll(src).map { m ->
        var depth = 1
        var i = m.range.last + 1
        while (i < src.length && depth > 0) {
            when (src[i]) {
                '(' -> depth++
                ')' -> depth--
            }
            i++
        }
        src.substring(m.range.last + 1, (i - 1).coerceAtLeast(m.range.last + 1))
    }.toList()

    fun violations(src: String): List<String> {
        val out = mutableListOf<String>()
        for (args in serverSocketCalls(src)) {
            val parts = splitTopLevel(args)
            val third = parts.getOrNull(2)?.trim().orEmpty()
            if (parts.size < 3 || third.isEmpty() || third == "null") out += "ServerSocket($args): no explicit bind address"
        }
        if (Regex("""InetSocketAddress\s*\(\s*[A-Za-z0-9_.]+\s*\)""").containsMatchIn(src)) out += "InetSocketAddress(port) binds the wildcard"
        if (src.contains("0.0.0.0") && !src.lineSequence().all { !it.contains("0.0.0.0") || it.trimStart().startsWith("*") || it.trimStart().startsWith("//") }) {
            out += "literal wildcard address 0.0.0.0"
        }
        if (Regex("""\b(ServerSocketChannel|AsynchronousServerSocketChannel|HttpServer)\b""").containsMatchIn(src)) out += "NIO/HTTP server socket"
        return out
    }

    private fun splitTopLevel(args: String): List<String> {
        if (args.isBlank()) return emptyList()
        val parts = mutableListOf<String>()
        var depth = 0
        val cur = StringBuilder()
        for (ch in args) {
            when (ch) {
                '(' -> depth++
                ')' -> depth--
            }
            if (ch == ',' && depth == 0) {
                parts += cur.toString()
                cur.clear()
            } else {
                cur.append(ch)
            }
        }
        parts += cur.toString()
        return parts
    }
}
