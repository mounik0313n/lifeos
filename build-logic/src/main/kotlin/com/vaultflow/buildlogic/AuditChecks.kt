package com.vaultflow.buildlogic

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.gradle.api.GradleException
import org.w3c.dom.Element

/** One source file handed to a scanner: repo-relative path (forward slashes) + full text. */
data class SourceText(val rel: String, val text: String)

/** A parsed allowlist line: `<kind>:<path> # <justification>` or `<path> # <justification>`. */
data class AllowEntry(val kind: String, val value: String, val reason: String)

/**
 * H4 audit guards. Pure functions only (no Gradle API) so the same code runs in the real tasks and in
 * [verifySelfTests] against the negative fixtures under `build-logic/guard-fixtures/`.
 *
 * Scanners work on a "code view" of each file: comments and the CONTENT of string/char literals are
 * blanked to spaces (offsets and line numbers are preserved), so `"android.intent.action.SEND"` or a
 * KDoc mentioning `java.io` never trips the code checks, while literal-aware checks (shell names,
 * remote URLs, wildcard bind addresses) read the literals separately.
 */
object AuditChecks {

    // ------------------------------------------------------------------ lexer

    data class Literal(val start: Int, val end: Int, val content: String)

    class Lexed(val code: String, val literals: List<Literal>) {
        fun lineOf(offset: Int): Int {
            var line = 1
            for (i in 0 until minOf(offset, code.length)) if (code[i] == '\n') line++
            return line
        }
    }

    /** Approximate Kotlin/Java lexer: blanks comments and literal contents, keeps quotes and newlines. */
    fun lex(text: String): Lexed {
        val out = StringBuilder(text.length)
        val literals = mutableListOf<Literal>()
        var i = 0
        fun blank(c: Char) = if (c == '\n' || c == '\r') c else ' '
        while (i < text.length) {
            val c = text[i]
            val next = if (i + 1 < text.length) text[i + 1] else '\u0000'
            when {
                c == '/' && next == '/' -> {
                    while (i < text.length && text[i] != '\n') { out.append(' '); i++ }
                }
                c == '/' && next == '*' -> {
                    var depth = 0
                    while (i < text.length) {
                        if (text.startsWith("/*", i)) { depth++; out.append("  "); i += 2; continue }
                        if (text.startsWith("*/", i)) {
                            depth--; out.append("  "); i += 2
                            if (depth == 0) break else continue
                        }
                        out.append(blank(text[i])); i++
                    }
                }
                text.startsWith("\"\"\"", i) -> {
                    out.append("\"\"\""); i += 3
                    val start = i
                    while (i < text.length && !text.startsWith("\"\"\"", i)) { out.append(blank(text[i])); i++ }
                    literals.add(Literal(start, i, text.substring(start, minOf(i, text.length))))
                    if (i < text.length) {
                        out.append("\"\"\""); i += 3
                        while (i < text.length && text[i] == '"') { out.append('"'); i++ }
                    }
                }
                c == '"' -> {
                    out.append('"'); i++
                    val start = i
                    val sb = StringBuilder()
                    while (i < text.length && text[i] != '"' && text[i] != '\n') {
                        if (text[i] == '\\' && i + 1 < text.length) {
                            sb.append(text[i + 1]); out.append("  "); i += 2; continue
                        }
                        sb.append(text[i]); out.append(' '); i++
                    }
                    literals.add(Literal(start, i, sb.toString()))
                    if (i < text.length && text[i] == '"') { out.append('"'); i++ }
                }
                c == '\'' -> {
                    // char literal: 'a', '\n', '\u0041'
                    val close = text.indexOf('\'', i + 1 + (if (next == '\\') 1 else 0))
                    if (close in (i + 1)..(i + 8)) {
                        out.append('\'')
                        for (k in i + 1 until close) out.append(blank(text[k]))
                        out.append('\'')
                        i = close + 1
                    } else {
                        out.append(c); i++
                    }
                }
                else -> { out.append(c); i++ }
            }
        }
        return Lexed(out.toString(), literals)
    }

    /** Text of a balanced `( ... )` group starting at [openIdx] (which must be '('), using the code view. */
    private fun argsSpan(code: String, openIdx: Int): IntRange? {
        var depth = 0
        for (k in openIdx until code.length) {
            when (code[k]) {
                '(' -> depth++
                ')' -> { depth--; if (depth == 0) return (openIdx + 1) until k }
            }
        }
        return null
    }

    /** Splits a top-level argument list (code view) into original-text arguments. */
    private fun topLevelArgs(code: String, original: String, span: IntRange): List<String> {
        val args = mutableListOf<String>()
        var depth = 0
        var start = span.first
        for (k in span) {
            when (code[k]) {
                '(', '[', '{' -> depth++
                ')', ']', '}' -> depth--
                ',' -> if (depth == 0) { args.add(original.substring(start, k).trim()); start = k + 1 }
            }
        }
        val last = original.substring(start, span.last + 1).trim()
        if (last.isNotEmpty() || args.isNotEmpty()) args.add(last)
        return args.filter { it.isNotEmpty() }
    }

    // ------------------------------------------------------------------ allowlists

    fun parseAllowlist(name: String, lines: List<String>): List<AllowEntry> =
        lines.map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .map { line ->
                val idx = line.indexOf('#')
                if (idx <= 0) throw GradleException("$name entry missing 1-line justification after '#': $line")
                val target = line.substring(0, idx).trim()
                val reason = line.substring(idx + 1).trim()
                if (reason.length < 10) throw GradleException("$name entry justification too short: $line")
                val colon = target.indexOf(':')
                if (colon > 0 && !target.substring(0, colon).contains('/')) {
                    AllowEntry(target.substring(0, colon), target.substring(colon + 1).trim(), reason)
                } else {
                    AllowEntry("", target, reason)
                }
            }

    private fun Collection<AllowEntry>.paths(kind: String): Set<String> =
        filter { it.kind == kind }.map { it.value }.toSet()

    // ------------------------------------------------------------------ verifyCommonMainPure

    private val PLATFORM_REF = Regex("""(?<![\w.])(java|javax|android|dalvik)\.[a-z_]\w*""")

    /** commonMain/commonTest must not import or fully-qualify JVM/Android platform packages. */
    fun findCommonMainImpurities(files: List<SourceText>): List<String> {
        val v = mutableListOf<String>()
        for (f in files) {
            val lx = lex(f.text)
            PLATFORM_REF.findAll(lx.code).forEach { m ->
                v.add("${f.rel}:${lx.lineOf(m.range.first)}: platform reference '${m.value}' in common source set")
            }

        }
        return v
    }

    // ------------------------------------------------------------------ verifyLoopbackHttp

    private val RAW_HTTP = listOf(
        "HttpClient.newBuilder" to Regex("""\bHttpClient\s*\.\s*newBuilder\b"""),
        "HttpClient.newHttpClient" to Regex("""\bHttpClient\s*\.\s*newHttpClient\b"""),
        "HttpClient(" to Regex("""(?<!\w)HttpClient\s*[({]"""),
        "URL(" to Regex("""(?<!\w)URL\s*\("""),
        ".toURL()" to Regex("""\.\s*toURL\s*\("""),
        "openConnection" to Regex("""\bopenConnection\s*\("""),
        "HttpURLConnection" to Regex("""\bHttpsURLConnection\b|\bHttpURLConnection\b"""),
        "OkHttpClient" to Regex("""\bOkHttpClient\b"""),
        "WebSocket" to Regex("""\bnewWebSocketBuilder\b|\bWebSocketClient\b"""),
    )
    private val LOOPBACK_HOST = Regex("""^https?://(127\.0\.0\.1|\[::1]|localhost)([:/]|$)""", RegexOption.IGNORE_CASE)
    private val URL_LITERAL = Regex("""(?i)\b(https?|wss?|ftp)://""")

    /**
     * Every HTTP client must live in a `loopback:` allowlisted file that calls `requireLoopback(`;
     * `external:` entries are allowed only under `androidLink/` (the one app that holds INTERNET).
     * Remote URL literals are forbidden anywhere in app code.
     */
    fun findRawHttp(files: List<SourceText>, allow: List<AllowEntry>): List<String> {
        val loopback = allow.paths("loopback")
        val external = allow.paths("external")
        val v = mutableListOf<String>()
        external.filterNot { it.startsWith("androidLink/") }.forEach {
            v.add("allowlist: external:$it is not under androidLink/ (only LINK may talk to non-loopback hosts)")
        }
        allow.filter { it.kind !in setOf("loopback", "external") }.forEach {
            v.add("allowlist: unknown entry kind '${it.kind}' for ${it.value} (use loopback: or external:)")
        }
        for (f in files) {
            val lx = lex(f.text)
            val hits = RAW_HTTP.flatMap { (label, re) -> re.findAll(lx.code).map { label to it.range.first }.toList() }
            if (hits.isNotEmpty()) {
                when {
                    f.rel in external -> Unit
                    f.rel in loopback -> if (!Regex("""\brequireLoopback\s*\(""").containsMatchIn(lx.code)) {
                        v.add("${f.rel}: allowlisted loopback HTTP file never calls requireLoopback(...)")
                    }
                    else -> hits.forEach { (label, off) ->
                        v.add("${f.rel}:${lx.lineOf(off)}: raw HTTP client '$label' outside the loopback allowlist")
                    }
                }
            }
            if (f.rel !in external) {
                lx.literals.forEach { lit ->
                    if (URL_LITERAL.containsMatchIn(lit.content) && !LOOPBACK_HOST.containsMatchIn(lit.content.trim())) {
                        v.add("${f.rel}:${lx.lineOf(lit.start)}: non-loopback URL literal \"${lit.content.take(60)}\"")
                    }
                }
            }
        }
        return v
    }

    // ------------------------------------------------------------------ verifyServerSocketsBound

    private val WILDCARD = Regex(
        """"0\.0\.0\.0"|"::"|"\[::]"|"::0"|anyLocalAddress|\bInet4Address\.ANY\b|\bnull\b""",
    )
    private val LISTENER_APIS = listOf(
        "ServerSocketChannel.open" to Regex("""\b(Asynchronous)?ServerSocketChannel\s*\.\s*open\b"""),
        "HttpServer.create" to Regex("""\bHttpsServer\s*\.\s*create\b|\bHttpServer\s*\.\s*create\b"""),
        "DatagramSocket(" to Regex("""(?<!\w)(DatagramSocket|MulticastSocket)\s*\("""),
        "ServerSocketFactory" to Regex("""\bServerSocketFactory\b"""),
    )

    /** No listening socket without an explicit, non-wildcard bind address. */
    fun findUnboundServerSockets(files: List<SourceText>, allow: List<AllowEntry>): List<String> {
        val exempt = allow.map { it.value }.toSet()
        val v = mutableListOf<String>()
        for (f in files) {
            val lx = lex(f.text)
            Regex("""(?<!\w)ServerSocket\s*\(""").findAll(lx.code).forEach { m ->
                val open = m.range.last
                val span = argsSpan(lx.code, open) ?: return@forEach
                val args = topLevelArgs(lx.code, f.text, span)
                val line = lx.lineOf(m.range.first)
                if (args.size < 3) {
                    if (f.rel !in exempt) {
                        v.add("${f.rel}:$line: ServerSocket(${args.joinToString()}) has no explicit bind address (use ServerSocket(port, backlog, addr))")
                    }
                } else if (WILDCARD.containsMatchIn(args[2])) {
                    v.add("${f.rel}:$line: ServerSocket bound to a wildcard/null address '${args[2]}'")
                }
            }
            Regex("""(?<!\w)InetSocketAddress\s*\(""").findAll(lx.code).forEach { m ->
                val span = argsSpan(lx.code, m.range.last) ?: return@forEach
                val args = topLevelArgs(lx.code, f.text, span)
                val line = lx.lineOf(m.range.first)
                if (args.size == 1) {
                    v.add("${f.rel}:$line: InetSocketAddress(${args[0]}) is a wildcard address (pass an explicit host)")
                } else if (args.isNotEmpty() && WILDCARD.containsMatchIn(args[0])) {
                    v.add("${f.rel}:$line: InetSocketAddress bound to a wildcard/null address '${args[0]}'")
                }
            }
            LISTENER_APIS.forEach { (label, re) ->
                re.findAll(lx.code).forEach { m ->
                    if (f.rel !in exempt) {
                        v.add("${f.rel}:${lx.lineOf(m.range.first)}: listener API '$label' outside the server-socket allowlist")
                    }
                }
            }
        }
        return v
    }

    // ------------------------------------------------------------------ verifyNoShellExec

    private val SHELL_NAME = Regex(
        """(?i)^(.*[\\/])?(cmd|powershell|pwsh|sh|bash|zsh|wsl|wscript|cscript|mshta|rundll32|regsvr32|bitsadmin|certutil)(\.exe|\.com)?$""",
    )
    private val SHELL_INVOCATION = Regex(
        """(?i)(\bcmd(\.exe)?\s+/[ck]\b|\bpowershell(\.exe)?\s+-|\bpwsh(\.exe)?\s+-|\b(ba|z|da|k)?sh\s+-c\b|-EncodedCommand\b|\bInvoke-Expression\b|\biex\s)""",
    )

    /**
     * No shell interpreters in app code: no `Runtime.exec`, no shell-name/shell-invocation literals, and
     * `ProcessBuilder` only in `process:` allowlisted files whose first argv element is not a shell.
     * `shell-literal:` entries exempt a file's literals only (e.g. a deny-list that names shells).
     */
    fun findShellExec(files: List<SourceText>, allow: List<AllowEntry>): List<String> {
        val process = allow.paths("process")
        val shellLiteral = allow.paths("shell-literal")
        val v = mutableListOf<String>()
        allow.filter { it.kind !in setOf("process", "shell-literal") }.forEach {
            v.add("allowlist: unknown entry kind '${it.kind}' for ${it.value} (use process: or shell-literal:)")
        }
        for (f in files) {
            val lx = lex(f.text)
            Regex("""\bgetRuntime\s*\(\s*\)\s*\.\s*exec\s*\(|\bRuntime\s*\.\s*exec\s*\(""").findAll(lx.code).forEach { m ->
                v.add("${f.rel}:${lx.lineOf(m.range.first)}: Runtime.exec is forbidden (string tokenising); use an allowlisted ProcessBuilder argv")
            }
            Regex("""(?<!\w)ProcessBuilder\s*\(|\.\s*command\s*\(""").findAll(lx.code).forEach { m ->
                val isCtor = m.value.contains("ProcessBuilder")
                val line = lx.lineOf(m.range.first)
                if (isCtor && f.rel !in process) {
                    v.add("${f.rel}:$line: ProcessBuilder outside the process allowlist")
                    return@forEach
                }
                if (!isCtor && f.rel !in process) return@forEach
                val span = argsSpan(lx.code, m.range.last) ?: return@forEach
                var first = topLevelArgs(lx.code, f.text, span).firstOrNull() ?: return@forEach
                val listCall = Regex("""^(listOf|mutableListOf|arrayOf|arrayListOf|List\.of|Arrays\.asList)\s*\((.*)""", RegexOption.DOT_MATCHES_ALL)
                    .find(first)
                if (listCall != null) first = listCall.groupValues[2].substringBefore(',').trim().removeSuffix(")")
                if (first.startsWith("\"")) {
                    val lit = first.trim('"')
                    if (SHELL_NAME.matches(lit)) v.add("${f.rel}:$line: process argv[0] is a shell interpreter \"$lit\"")
                }
            }
            if (f.rel !in shellLiteral) {
                lx.literals.forEach { lit ->
                    val s = lit.content.trim()
                    if (SHELL_NAME.matches(s) || SHELL_INVOCATION.containsMatchIn(s)) {
                        v.add("${f.rel}:${lx.lineOf(lit.start)}: shell interpreter literal \"${s.take(60)}\"")
                    }
                }
            }
        }
        return v
    }

    // ------------------------------------------------------------------ verifyNoContentLogging

    private val LOG_CALL = Regex(
        """(?<!\w)(Log\s*\.\s*[vdiwe]|Log\s*\.\s*wtf|println|print|System\s*\.\s*(out|err)\s*\.\s*print\w*|logger\s*\.\s*(info|debug|warn|error|lifecycle|trace)|log)\s*\(""",
    )
    private val SENSITIVE_SEGMENT = Regex(
        """(?i)^(text|title|body|content|prompt|completion|response|raw|rawtext|query|transcript|summary|note|notes|reply|utterance|caption|payload|plaintext)$|(Text|Title|Body|Prompt|Content|Transcript|Payload)$""",
    )

    /** Metadata of a content value (its length, size, id) is fine to log; the value itself is not. */
    private val SAFE_LAST = setOf("length", "size", "count", "isEmpty", "isNotEmpty", "isBlank", "isNotBlank", "hashCode", "id")

    /** String transforms keep the content: `summary.take(80)` is still the summary. */
    private val CONTENT_TRANSFORMS = setOf(
        "take", "takeLast", "trim", "substring", "lowercase", "uppercase", "replace", "toString",
        "joinToString", "lines", "split", "first", "last", "removePrefix", "removeSuffix", "orEmpty",
    )

    private fun isSensitivePath(path: String): Boolean {
        val segs = path.split('.')
        val last = segs.last()
        if (SENSITIVE_SEGMENT.containsMatchIn(last)) return true
        if (segs.size == 1 || last in SAFE_LAST) return false
        // `transcript.language` / `reply.length` are metadata; `summary.take` / `body.trim` are content.
        return last in CONTENT_TRANSFORMS && segs.dropLast(1).any { SENSITIVE_SEGMENT.containsMatchIn(it) }
    }

    private fun sensitiveRefs(argOriginal: String, argCode: String): List<String> {
        val hits = mutableListOf<String>()
        // string-template references: "$title", "${item.body}"
        Regex("""\$\{?\s*([A-Za-z_][\w]*(?:\s*\??\.\s*[A-Za-z_]\w*)*)""").findAll(argOriginal).forEach { m ->
            val path = m.groupValues[1].replace(" ", "").replace("?.", ".")
            if (isSensitivePath(path)) hits.add("\$$path")
        }
        // bare identifiers passed outside string literals: println(prompt), log(resp.body)
        Regex("""(?<![\w"$.])([A-Za-z_]\w*(?:\??\.[A-Za-z_]\w*)*)""").findAll(argCode).forEach { m ->
            val path = m.groupValues[1].replace("?.", ".")
            if (isSensitivePath(path)) hits.add(path)
        }
        return hits.distinct()
    }

    /** ARCHITECTURE s19 "no content in logs": log/print calls must not interpolate or pass content-like values. */
    fun findContentLogging(files: List<SourceText>, allow: List<AllowEntry>): List<String> {
        val exempt = allow.map { it.value }.toSet()
        val v = mutableListOf<String>()
        for (f in files) {
            if (f.rel in exempt) continue
            val lx = lex(f.text)
            LOG_CALL.findAll(lx.code).forEach { m ->
                val span = argsSpan(lx.code, m.range.last) ?: return@forEach
                if (span.isEmpty()) return@forEach
                val refs = sensitiveRefs(f.text.substring(span.first, span.last + 1), lx.code.substring(span.first, span.last + 1))
                if (refs.isNotEmpty()) {
                    v.add("${f.rel}:${lx.lineOf(m.range.first)}: log/print call carries content-like value(s) ${refs.joinToString()} (log ids/codes only)")
                }
            }
        }
        return v
    }
    // ------------------------------------------------------------------ verifyIcuSafeRegex

    private val REGEX_CALL = Regex("""(?<![\w.])Regex\s*\(|\bPattern\s*\.\s*compile\s*\(""")
    private val TO_REGEX = Regex("""\.\s*toRegex\s*\(""")
    private val QUANTIFIER = Regex("""\{\d+(,\d*)?\}""")

    /**
     * Turns the source text of a Kotlin string literal (between the quotes) into the regex pattern it denotes:
     * escapes are decoded in plain strings, string templates (`$x`, `${...}`) become a neutral `X`. Raw strings
     * keep backslashes; `${'$'}` is a literal dollar.
     */
    internal fun literalPattern(src: String, raw: Boolean): String {
        val sb = StringBuilder()
        var i = 0
        while (i < src.length) {
            val c = src[i]
            when {
                !raw && c == '\\' && i + 1 < src.length -> {
                    sb.append(src[i + 1]); i += 2
                }
                c == '$' && i + 1 < src.length && src[i + 1] == '{' -> {
                    var depth = 0
                    var k = i + 1
                    while (k < src.length) {
                        if (src[k] == '{') depth++
                        if (src[k] == '}') { depth--; if (depth == 0) break }
                        k++
                    }
                    val inner = src.substring(i + 2, minOf(k, src.length))
                    sb.append(if (inner == "'$'") "$" else "X")
                    i = k + 1
                }
                c == '$' && i + 1 < src.length && (src[i + 1].isLetter() || src[i + 1] == '_') -> {
                    var k = i + 1
                    while (k < src.length && (src[k].isLetterOrDigit() || src[k] == '_')) k++
                    sb.append('X'); i = k
                }
                else -> { sb.append(c); i++ }
            }
        }
        return sb.toString()
    }

    /**
     * Offsets (in [pattern]) of `{` / `}` that ICU (Android's regex engine) rejects or reads differently from the
     * JVM: anything that is not escaped, not a quantifier `{n}` `{n,}` `{n,m}`, and not the body of `\p{..}`,
     * `\P{..}`, `\x{..}` or `\N{..}`. The JVM accepts a bare `}` (and `{` in some places); ICU throws.
     */
    fun icuUnsafeBraces(pattern: String): List<Int> {
        val bad = mutableListOf<Int>()
        var i = 0
        while (i < pattern.length) {
            val c = pattern[i]
            when {
                c == '\\' && i + 1 < pattern.length -> {
                    val n = pattern[i + 1]
                    if (n in "pPxN" && i + 2 < pattern.length && pattern[i + 2] == '{') {
                        val close = pattern.indexOf('}', i + 3)
                        i = if (close < 0) pattern.length else close + 1
                    } else {
                        i += 2
                    }
                }
                c == '{' -> {
                    val q = QUANTIFIER.find(pattern, i)?.takeIf { it.range.first == i }
                    if (q != null) i = q.range.last + 1 else { bad.add(i); i++ }
                }
                c == '}' -> { bad.add(i); i++ }
                else -> i++
            }
        }
        return bad
    }

    /** Regex string literals (`Regex("…")`, `Pattern.compile("…")`, `"…".toRegex()`) must be ICU-safe. */
    fun findIcuUnsafeRegex(files: List<SourceText>): List<String> {
        val v = mutableListOf<String>()
        for (f in files) {
            val lx = lex(f.text)
            val checked = mutableSetOf<Int>()
            fun check(lit: Literal) {
                if (!checked.add(lit.start)) return
                val raw = lit.start >= 3 && f.text.startsWith("\"\"\"", lit.start - 3)
                val pattern = literalPattern(f.text.substring(lit.start, lit.end), raw)
                val bad = icuUnsafeBraces(pattern)
                if (bad.isNotEmpty()) {
                    val chars = bad.map { pattern[it] }.distinct().joinToString(" ") { "'$it'" }
                    v.add("${f.rel}:${lx.lineOf(lit.start)}: regex literal has unescaped $chars that is not a quantifier (ICU/Android throws; escape it)")
                }
            }
            REGEX_CALL.findAll(lx.code).forEach { m ->
                val span = argsSpan(lx.code, m.range.last) ?: return@forEach
                if (span.isEmpty()) return@forEach
                // First top-level argument only (the pattern); options / flags follow it.
                var depth = 0
                var end = span.last + 1
                for (k in span) {
                    when (lx.code[k]) {
                        '(', '[', '{' -> depth++
                        ')', ']', '}' -> depth--
                        ',' -> if (depth == 0) { end = k; break }
                    }
                }
                lx.literals.filter { it.start in span.first until end }.forEach(::check)
            }
            TO_REGEX.findAll(lx.code).forEach { m ->
                // The receiver literal ends right before `.toRegex(` (only quotes / whitespace in between).
                val lit = lx.literals.lastOrNull { it.end <= m.range.first } ?: return@forEach
                if (lx.code.substring(lit.end, m.range.first).all { it == '"' || it.isWhitespace() }) check(lit)
            }
        }
        return v
    }

    // ------------------------------------------------------------------ verifyNoTelemetry (sources/build scripts)

    private val TELEMETRY_PACKAGES = Regex(
        """(?<![\w.])(com\.google\.firebase|com\.google\.android\.gms\.(analytics|measurement|ads)|com\.crashlytics|io\.sentry|com\.bugsnag|com\.microsoft\.appcenter|com\.amplitude|com\.mixpanel|com\.segment|com\.datadog|com\.newrelic|io\.opentelemetry|com\.posthog|com\.flurry|com\.instabug|io\.embrace|com\.appsflyer|com\.adjust|io\.branch|com\.onesignal|com\.braze|com\.heapanalytics|org\.acra|com\.google\.mlkit)\.\w""",
    )
    private val TELEMETRY_PLUGINS = Regex(
        """(?i)(com\.google\.gms\.google-services|com\.google\.firebase\.(crashlytics|appdistribution|firebase-perf)|io\.sentry\.|com\.bugsnag|com\.newrelic|com\.datadoghq|com\.appcenter|com\.instabug|io\.embrace)""",
    )
    private val TELEMETRY_MANIFEST = Regex(
        """(?i)(io\.sentry\.dsn|com\.google\.firebase|firebase_(analytics|crashlytics)_collection|com\.google\.android\.gms\.ads|com\.bugsnag\.android\.API_KEY|com\.newrelic|com\.datadog|appcenter)""",
    )

    /** Kotlin/Java sources: no telemetry SDK imports; build scripts: no telemetry plugins; manifests: no SDK keys. */
    fun findTelemetryInSources(files: List<SourceText>): List<String> {
        val v = mutableListOf<String>()
        for (f in files) {
            when {
                f.rel.endsWith(".gradle.kts") || f.rel.endsWith(".gradle") || f.rel.endsWith(".toml") -> {
                    f.text.lines().forEachIndexed { i, l ->
                        val t = l.trim()
                        if (!t.startsWith("//") && !t.startsWith("#") && TELEMETRY_PLUGINS.containsMatchIn(t)) {
                            v.add("${f.rel}:${i + 1}: telemetry/analytics Gradle plugin reference '${t.take(80)}'")
                        }
                    }
                }
                f.rel.endsWith(".xml") -> f.text.lines().forEachIndexed { i, l ->
                    if (TELEMETRY_MANIFEST.containsMatchIn(l)) v.add("${f.rel}:${i + 1}: telemetry SDK manifest key '${l.trim().take(80)}'")
                }
                else -> {
                    val lx = lex(f.text)
                    TELEMETRY_PACKAGES.findAll(lx.code).forEach { m ->
                        v.add("${f.rel}:${lx.lineOf(m.range.first)}: telemetry SDK reference '${m.value}'")
                    }
                }
            }
        }
        return v
    }

    // ------------------------------------------------------------------ verifyNoSecretsInRepo

    private val SECRET_PATH = Regex(
        """(?i)(\.(jks|keystore|p12|pfx|pem|key|age|db|db-wal|db-shm|sqlite|sqlite3|gguf|litertlm|onnx|kdbx)$|(^|/)(signing\.properties|local\.properties|golden\.md|id_rsa|id_ed25519|\.env)$|(^|/)notes/|(^|/)backups/)""",
    )

    /** Synthetic paths that `.gitignore` must ignore (checked with `git check-ignore --no-index`). */
    val MUST_BE_IGNORED: List<String> = listOf(
        "x.jks", "app/x.keystore", "signing.properties", "keys/signing.properties", "x.p12",
        "a/b.age", "x.db", "x.db-wal", "x.db-shm", "x.sqlite", "golden.md", "notes/x.md",
        "backups/x.bin", "local.properties", "m.gguf", "m.litertlm", "m.onnx",
    )

    private val PRIVATE_KEY_MARKERS: List<Regex> = listOf(
        Regex("-----BEGIN (RSA |EC |DSA |OPENSSH |ENCRYPTED )?PRIVATE " + "KEY-----"),
        Regex("AGE-SECRET-" + "KEY-1[0-9A-Z]{20,}"),
        Regex("(?i)(storePassword|keyPassword)\\s*=\\s*\"[^\"$]" + "{4,}\""),
    )

    fun findSecretViolations(
        tracked: List<String>,
        isIgnored: (String) -> Boolean,
        readText: (String) -> String?,
    ): List<String> {
        val v = mutableListOf<String>()
        tracked.filter { SECRET_PATH.containsMatchIn(it) }.forEach { v.add("tracked by git (forbidden secret/data file): $it") }
        MUST_BE_IGNORED.filterNot(isIgnored).forEach { v.add(".gitignore does not ignore '$it'") }
        val isTestPath = Regex("""(^|/)src/[A-Za-z]*[Tt]est[A-Za-z]*/|(^|/)build-logic/guard-fixtures/""")
        tracked.filter { !SECRET_PATH.containsMatchIn(it) && !isTestPath.containsMatchIn(it) }.forEach { path ->
            val text = readText(path) ?: return@forEach
            PRIVATE_KEY_MARKERS.forEach { re ->
                if (re.containsMatchIn(text)) v.add("$path: contains private-key / password material (${re.pattern.take(30)}...)")
            }
        }
        return v
    }

    // ------------------------------------------------------------------ verifyCoreManifestPermissions

    private val ALWAYS_FORBIDDEN = setOf(
        "android.permission.INTERNET",
        "android.permission.ACCESS_WIFI_STATE",
        "android.permission.CHANGE_WIFI_STATE",
        "android.permission.CHANGE_NETWORK_STATE",
        "android.permission.READ_CONTACTS",
        "android.permission.READ_SMS",
        "android.permission.RECEIVE_SMS",
        "android.permission.SEND_SMS",
        // READ_CALL_LOG moved to the reviewed allowlist by owner decision 2026-12-26 (call METADATA only, numbers hashed).
        "android.permission.ACCESS_FINE_LOCATION",
        "android.permission.ACCESS_BACKGROUND_LOCATION",
        "android.permission.MANAGE_EXTERNAL_STORAGE",
        "android.permission.REQUEST_INSTALL_PACKAGES",
        "android.permission.QUERY_ALL_PACKAGES",
        "android.permission.SYSTEM_ALERT_WINDOW",
        "android.permission.BIND_ACCESSIBILITY_SERVICE",
        "com.google.android.gms.permission.AD_ID",
    )

    /** Every `<uses-permission*>` in the merged CORE manifest must be allowlisted; INTERNET & co. never. */
    fun findPermissionViolations(manifest: File, allow: List<AllowEntry>, applicationId: String): List<String> {
        val ns = "http://schemas.android.com/apk/res/android"
        val doc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(manifest)
        val declared = mutableSetOf<String>()
        for (tag in listOf("uses-permission", "uses-permission-sdk-23", "uses-permission-sdk-m")) {
            val nodes = doc.getElementsByTagName(tag)
            for (i in 0 until nodes.length) {
                declared.add((nodes.item(i) as Element).getAttributeNS(ns, "name").replace("\${applicationId}", applicationId))
            }
        }
        val allowed = allow.map { it.value.replace("\${applicationId}", applicationId) }.toSet()
        val v = mutableListOf<String>()
        allowed.filter { it in ALWAYS_FORBIDDEN }.forEach { v.add("allowlist contains permanently forbidden permission $it") }
        declared.sorted().forEach { p ->
            when {
                p in ALWAYS_FORBIDDEN -> v.add("merged manifest declares FORBIDDEN permission $p")
                p !in allowed -> v.add("merged manifest declares unreviewed permission $p (add to permission allowlist with justification)")
            }
        }
        return v
    }

    // ------------------------------------------------------------------ inbound share (P0-3)

    /**
     * `android.intent.action.SEND` may appear in the CORE manifest ONLY as an inbound share filter of an activity
     * reviewed as `inbound-share:<activity>` in the outbound-intent allowlist, and that filter must be exactly:
     * action SEND, category DEFAULT, `<data android:mimeType="text/plain"/>` (no scheme / host / path). SENDTO,
     * `<queries>` SEND entries, and SEND on any other component stay violations.
     */
    fun findInboundShareViolations(manifest: File, allowlist: Set<String>): List<String> {
        val ns = "http://schemas.android.com/apk/res/android"
        val doc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder().parse(manifest)
        val v = mutableListOf<String>()
        val actions = doc.getElementsByTagName("action")
        for (i in 0 until actions.length) {
            val action = actions.item(i) as Element
            val name = action.getAttributeNS(ns, "name")
            if (name == "android.intent.action.SENDTO") { v.add("manifest: contains forbidden android.intent.action.SENDTO"); continue }
            if (name != "android.intent.action.SEND") continue
            val filter = action.parentNode as? Element
            val owner = filter?.parentNode as? Element
            val ownerName = owner?.getAttributeNS(ns, "name").orEmpty()
            if (filter?.tagName != "intent-filter" || owner?.tagName != "activity" || "inbound-share:$ownerName" !in allowlist) {
                v.add("manifest: android.intent.action.SEND outside a reviewed inbound-share activity (${owner?.tagName}:$ownerName)")
                continue
            }
            val kids = (0 until filter.childNodes.length).mapNotNull { filter.childNodes.item(it) as? Element }
            val otherActions = kids.filter { it.tagName == "action" && it.getAttributeNS(ns, "name") != "android.intent.action.SEND" }
            val badCategories = kids.filter { it.tagName == "category" && it.getAttributeNS(ns, "name") != "android.intent.category.DEFAULT" }
            val data = kids.filter { it.tagName == "data" }
            val badData = data.filter { d ->
                (0 until d.attributes.length).any { k -> d.attributes.item(k).localName != "mimeType" } || d.getAttributeNS(ns, "mimeType") != "text/plain"
            }
            if (otherActions.isNotEmpty() || badCategories.isNotEmpty() || data.isEmpty() || badData.isNotEmpty() ||
                kids.any { it.tagName !in setOf("action", "category", "data") }
            ) {
                v.add("manifest: inbound-share filter of $ownerName must be exactly SEND + DEFAULT + mimeType text/plain")
            }
        }
        return v
    }

    // ------------------------------------------------------------------ self-tests (negative fixtures)

    private fun fixtures(root: File, dir: String): List<SourceText> {
        val base = File(root, dir)
        if (!base.isDirectory) throw GradleException("Audit self-test fixture dir missing: ${base.path}")
        return base.walkTopDown().filter { it.isFile }.sortedBy { it.path }
            .map { SourceText("$dir/" + it.relativeTo(base).invariantSeparatorsPath, it.readText(Charsets.UTF_8)) }
            .toList()
    }

    private fun expect(name: String, violations: List<String>, mustContain: List<String>, forbidden: List<String> = emptyList()) {
        for (needle in mustContain) {
            if (violations.none { it.contains(needle) }) {
                throw GradleException("Audit guard self-test FAILED [$name]: expected a violation containing '$needle'; got:\n" +
                    violations.joinToString("\n") { "  - $it" })
            }
        }
        for (needle in forbidden) {
            violations.firstOrNull { it.contains(needle) }?.let {
                throw GradleException("Audit guard self-test FAILED [$name]: clean fixture falsely flagged: $it")
            }
        }
    }

    /** Runs every audit scanner against `build-logic/guard-fixtures/`; throws on any missed or false hit. */
    fun verifySelfTests(fixtureRoot: File): Int {
        var checks = 0

        val common = findCommonMainImpurities(fixtures(fixtureRoot, "common-main"))
        expect("commonMainPure", common,
            listOf("Impure.kt:3: platform reference 'java.io'", "Impure.kt:7: platform reference 'java.util'",
                "Impure.kt:8: platform reference 'android.util'", "Impure.kt:9: platform reference 'javax.crypto'"),
            listOf("Clean.kt"))
        checks += 5

        val httpAllow = parseAllowlist("fixture", listOf(
            "loopback:loopback-http/GuardedClient.kt # fixture: calls requireLoopback before building the client",
            "loopback:loopback-http/UnguardedClient.kt # fixture: allowlisted but never calls requireLoopback",
        ))
        val http = findRawHttp(fixtures(fixtureRoot, "loopback-http"), httpAllow)
        expect("loopbackHttp", http,
            listOf("RawClient.kt:4: raw HTTP client 'HttpClient.newBuilder'", "RawClient.kt:9: raw HTTP client 'URL('",
                "RawClient.kt:9: non-loopback URL literal", "UnguardedClient.kt: allowlisted loopback HTTP file never calls requireLoopback"),
            listOf("GuardedClient.kt"))
        expect("loopbackHttp-external", findRawHttp(emptyList(), parseAllowlist("fixture",
            listOf("external:desk/src/main/kotlin/X.kt # fixture: external outside androidLink must fail"))),
            listOf("is not under androidLink/"))
        checks += 6

        val sock = findUnboundServerSockets(fixtures(fixtureRoot, "server-socket"), emptyList())
        expect("serverSocketsBound", sock,
            listOf("Unbound.kt:5: ServerSocket(8080) has no explicit bind address",
                "Unbound.kt:6: ServerSocket bound to a wildcard/null address",
                "Unbound.kt:7: InetSocketAddress(9000) is a wildcard address",
                "Unbound.kt:8: listener API 'DatagramSocket('"),
            listOf("Bound.kt"))
        checks += 5

        val procAllow = parseAllowlist("fixture", listOf(
            "process:shell-exec/AllowlistedShell.kt # fixture: allowlisted file whose argv[0] is a shell must still fail",
            "process:shell-exec/AllowlistedClean.kt # fixture: allowlisted argv built from a settings path",
        ))
        val shell = findShellExec(fixtures(fixtureRoot, "shell-exec"), procAllow)
        expect("noShellExec", shell,
            listOf("AllowlistedShell.kt:5: process argv[0] is a shell interpreter \"cmd\"",
                "AllowlistedShell.kt:6: process argv[0] is a shell interpreter \"powershell.exe\"",
                "Unlisted.kt:5: ProcessBuilder outside the process allowlist",
                "Unlisted.kt:6: Runtime.exec is forbidden",
                "Unlisted.kt:7: shell interpreter literal \"sh -c"),
            listOf("AllowlistedClean.kt"))
        checks += 6

        val logs = findContentLogging(fixtures(fixtureRoot, "content-logging"), emptyList())
        expect("noContentLogging", logs,
            listOf("Leaky.kt:5: log/print call carries content-like value(s) \$title", "Leaky.kt:6: log/print call carries content-like value(s) prompt",
                "Leaky.kt:7: log/print call carries content-like value(s) \$response.body", "Leaky.kt:8: log/print call carries content-like value(s) \$ep.summary.take", "Leaky.kt:9: log/print call carries content-like value(s) \$item.rawText"),
            listOf("Clean.kt"))
        checks += 5

        val icu = findIcuUnsafeRegex(fixtures(fixtureRoot, "regex-icu"))
        expect("icuSafeRegex", icu,
            listOf("Bad.kt:4: regex literal has unescaped '}'", "Bad.kt:5: regex literal has unescaped '{'",
                "Bad.kt:6: regex literal has unescaped '}'", "Bad.kt:7: regex literal has unescaped '{' '}'",
                "Bad.kt:8: regex literal has unescaped '}'"),
            listOf("Clean.kt"))
        checks += 6
        val tele = findTelemetryInSources(fixtures(fixtureRoot, "telemetry"))
        expect("noTelemetry-sources", tele,
            listOf("Tracker.kt:3: telemetry SDK reference 'com.google.firebase.a", "Tracker.kt:4: telemetry SDK reference 'io.sentry.S",
                "bad.gradle.kts:2: telemetry/analytics Gradle plugin", "AndroidManifest.xml:4: telemetry SDK manifest key"),
            listOf("Clean.kt"))
        val badDeps = listOf("debugRuntimeClasspath|com.google.android.datatransport:transport-runtime|3.0.0",
            "runtimeClasspath|com.google.mlkit:barcode-scanning|17.0.0", "runtimeClasspath|io.sentry:sentry|8.0.0")
        if (GuardChecks.findTelemetryViolations(badDeps).size != 3) {
            throw GradleException("Audit guard self-test FAILED [noTelemetry-deps]: missed datatransport/mlkit/sentry")
        }
        checks += 6

        val secretBlob = "x\n" + "-----BEGIN OPENSSH PRIVATE " + "KEY-----\nabc\n"
        val secrets = findSecretViolations(
            tracked = listOf("app/release.jks", "docs/ok.md", "docs/leak.txt", "shared/src/desktopTest/kotlin/AgeVector.kt", "notes/diary.md"),
            isIgnored = { it != "signing.properties" && it != "a/b.age" },
            readText = { p -> when (p) { "docs/leak.txt" -> secretBlob; "shared/src/desktopTest/kotlin/AgeVector.kt" -> secretBlob; else -> "clean" } },
        )
        expect("noSecretsInRepo", secrets,
            listOf("tracked by git (forbidden secret/data file): app/release.jks", "tracked by git (forbidden secret/data file): notes/diary.md",
                ".gitignore does not ignore 'signing.properties'", ".gitignore does not ignore 'a/b.age'", "docs/leak.txt: contains private-key"),
            listOf("docs/ok.md", "AgeVector.kt"))
        checks += 6

        val permAllow = parseAllowlist("fixture", listOf(
            "android.permission.POST_NOTIFICATIONS # fixture: reviewed permission",
            "\${applicationId}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION # fixture: androidx core placeholder",
        ))
        val perms = findPermissionViolations(File(fixtureRoot, "manifest/AndroidManifest-bad.xml"), permAllow, "com.example.core")
        expect("coreManifestPermissions", perms,
            listOf("FORBIDDEN permission android.permission.INTERNET", "unreviewed permission android.permission.CAMERA"),
            listOf("POST_NOTIFICATIONS", "DYNAMIC_RECEIVER"))
        val permsGood = findPermissionViolations(File(fixtureRoot, "manifest/AndroidManifest-good.xml"), permAllow, "com.example.core")
        if (permsGood.isNotEmpty()) throw GradleException("Audit guard self-test FAILED [coreManifestPermissions]: clean manifest flagged: $permsGood")
        val forbiddenAllow = parseAllowlist("fixture", listOf("android.permission.INTERNET # fixture: must be rejected even if allowlisted"))
        expect("coreManifestPermissions-allowlist", findPermissionViolations(File(fixtureRoot, "manifest/AndroidManifest-good.xml"), forbiddenAllow, "x"),
            listOf("allowlist contains permanently forbidden permission android.permission.INTERNET"))
        checks += 5

        val shareAllow = setOf("inbound-share:com.example.core.ShareActivity")
        expect("inboundShare", findInboundShareViolations(File(fixtureRoot, "manifest/AndroidManifest-share-bad.xml"), shareAllow),
            listOf("SEND outside a reviewed inbound-share activity (activity:com.example.core.Unreviewed)",
                "SEND outside a reviewed inbound-share activity (receiver:com.example.core.Sneaky)",
                "inbound-share filter of com.example.core.ShareActivity must be exactly", "forbidden android.intent.action.SENDTO"))
        val shareGood = findInboundShareViolations(File(fixtureRoot, "manifest/AndroidManifest-share-good.xml"), shareAllow)
        if (shareGood.isNotEmpty()) throw GradleException("Audit guard self-test FAILED [inboundShare]: clean manifest flagged: $shareGood")
        checks += 5

        try {
            parseAllowlist("fixture", listOf("process:desk/src/main/kotlin/X.kt"))
            throw GradleException("Audit guard self-test FAILED [allowlist]: entry without justification accepted")
        } catch (e: GradleException) {
            if (e.message?.contains("self-test FAILED") == true) throw e
        }
        checks += 1
        return checks
    }
}
