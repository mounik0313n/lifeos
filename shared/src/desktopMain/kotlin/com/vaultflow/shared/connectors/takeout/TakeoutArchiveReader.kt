package com.vaultflow.shared.connectors.takeout

import java.io.File
import java.io.InputStream
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.zip.ZipFile

/** Why a Takeout entry was not read (content-free reason codes; entry names are never logged). */
enum class TakeoutReject { UNSAFE_PATH, OVERSIZED, TOTAL_LIMIT, TOO_MANY_FILES, NOT_UTF8, UNREADABLE }

data class TakeoutReadResult(
    val files: List<TakeoutFile>,
    val rejected: Map<TakeoutReject, Int>,
    /** Entries that are not Tasks/Calendar/Keep/Fit/Contacts (Photos, Drive, Mail…): skipped unread. */
    val ignored: Int,
) {
    val rejectedCount: Int get() = rejected.values.sum()
}

/**
 * Desk-side reader for a Google Takeout export: a `.zip` (or a folder holding the extracted export and/or several
 * `takeout-*.zip` parts). Nothing is ever extracted to disk.
 * - Zip-slip: entry names with `..`, absolute paths, drive letters, NUL or backslash tricks are refused (and we
 *   never write files anyway). In folder mode symbolic links are not followed and every file must resolve inside
 *   the chosen root.
 * - Size: only candidate entries ([TakeoutPaths.isCandidate]) are read, each through a counting stream capped at
 *   [Limits.maxFileBytes] (the zip header's size is not trusted, so zip bombs stop at the cap), plus a total cap.
 * - Text must be valid UTF-8 (malformed input is refused, not guessed).
 */
object TakeoutArchiveReader {
    data class Limits(
        val maxFileBytes: Long = 16L shl 20,
        val maxTotalBytes: Long = 192L shl 20,
        val maxFiles: Int = 25_000,
        val maxZipParts: Int = 20,
    )

    fun read(source: File, limits: Limits = Limits()): TakeoutReadResult {
        val acc = Acc(limits)
        when {
            source.isDirectory -> readFolder(source, acc)
            source.isFile -> readZip(source, acc)
            else -> acc.reject(TakeoutReject.UNREADABLE)
        }
        return TakeoutReadResult(acc.files, acc.rejected, acc.ignored)
    }

    /** Zip-slip / traversal check on a zip entry name. */
    fun isSafeEntryName(name: String): Boolean {
        if (name.isEmpty() || name.length > 1024 || name.contains('\u0000')) return false
        val n = name.replace('\\', '/')
        if (n.startsWith("/") || Regex("^[A-Za-z]:").containsMatchIn(n)) return false
        return n.split('/').none { it == ".." }
    }

    private class Acc(val limits: Limits) {
        val files = ArrayList<TakeoutFile>()
        val rejected = LinkedHashMap<TakeoutReject, Int>()
        var ignored = 0
        var total = 0L
        var stopped = false

        fun reject(r: TakeoutReject) { rejected[r] = (rejected[r] ?: 0) + 1 }
    }

    private fun readZip(file: File, acc: Acc) {
        val zip = try { ZipFile(file, Charsets.UTF_8) } catch (e: Exception) { acc.reject(TakeoutReject.UNREADABLE); return }
        zip.use { z ->
            val entries = try { z.entries().toList() } catch (e: Exception) { acc.reject(TakeoutReject.UNREADABLE); return }
            for (entry in entries) {
                if (entry.isDirectory) continue
                if (!isSafeEntryName(entry.name)) { acc.reject(TakeoutReject.UNSAFE_PATH); continue }
                if (!TakeoutPaths.isCandidate(entry.name)) { acc.ignored++; continue }
                if (!admit(acc)) continue
                val bytes = try { z.getInputStream(entry).use { capped(it, acc.limits.maxFileBytes) } } catch (e: Exception) { null }
                take(acc, TakeoutPaths.normalize(entry.name), bytes)
            }
        }
    }

    private fun readFolder(root: File, acc: Acc) {
        val rootPath = try { root.toPath().toRealPath() } catch (e: Exception) { acc.reject(TakeoutReject.UNREADABLE); return }
        var zips = 0
        val paths: List<Path> = try {
            Files.walk(rootPath, 12).use { s -> s.filter { Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) }.toList() }
        } catch (e: Exception) { acc.reject(TakeoutReject.UNREADABLE); return }
        for (p in paths.sorted()) {
            val rel = rootPath.relativize(p).toString().replace('\\', '/')
            val real = try { p.toRealPath() } catch (e: Exception) { null }
            if (real == null || !real.startsWith(rootPath) || Files.isSymbolicLink(p) || !isSafeEntryName(rel)) {
                acc.reject(TakeoutReject.UNSAFE_PATH); continue
            }
            if (rel.lowercase().endsWith(".zip")) {
                if (++zips > acc.limits.maxZipParts) { acc.reject(TakeoutReject.TOO_MANY_FILES); continue }
                readZip(p.toFile(), acc)
                continue
            }
            if (!TakeoutPaths.isCandidate(rel)) { acc.ignored++; continue }
            if (!admit(acc)) continue
            val bytes = try { Files.newInputStream(p, LinkOption.NOFOLLOW_LINKS).use { capped(it, acc.limits.maxFileBytes) } } catch (e: Exception) { null }
            take(acc, rel, bytes)
        }
    }

    private fun admit(acc: Acc): Boolean {
        if (acc.stopped) { acc.reject(TakeoutReject.TOTAL_LIMIT); return false }
        if (acc.files.size >= acc.limits.maxFiles) { acc.reject(TakeoutReject.TOO_MANY_FILES); return false }
        return true
    }

    private fun take(acc: Acc, path: String, bytes: ByteArray?) {
        when {
            bytes == null -> acc.reject(TakeoutReject.UNREADABLE)
            bytes.size.toLong() > acc.limits.maxFileBytes -> acc.reject(TakeoutReject.OVERSIZED)
            acc.total + bytes.size > acc.limits.maxTotalBytes -> { acc.stopped = true; acc.reject(TakeoutReject.TOTAL_LIMIT) }
            else -> {
                val text = utf8(bytes)
                if (text == null) acc.reject(TakeoutReject.NOT_UTF8) else {
                    acc.total += bytes.size
                    acc.files += TakeoutFile(path, text)
                }
            }
        }
    }

    /** Reads at most [max] + 1 bytes, so an over-size entry is detected without reading it whole. */
    private fun capped(input: InputStream, max: Long): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(64 * 1024)
        var n = 0L
        while (n <= max) {
            val r = input.read(buf, 0, minOf(buf.size.toLong(), max + 1 - n).toInt())
            if (r < 0) break
            out.write(buf, 0, r)
            n += r
        }
        return out.toByteArray()
    }

    private fun utf8(bytes: ByteArray): String? = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(java.nio.ByteBuffer.wrap(bytes)).toString()
    } catch (e: CharacterCodingException) {
        null
    }
}

/**
 * Watch folder (optional): new `takeout-*.zip` files (or folders named `Takeout…`) in a folder the owner chose.
 * Returns the ones not in [seen] (absolute paths), oldest first, so Desk can OFFER to import them; it never
 * imports on its own.
 */
object TakeoutWatch {
    fun newExports(folder: File, seen: Set<String>): List<File> {
        val kids = folder.listFiles() ?: return emptyList()
        return kids.filter { f ->
            val n = f.name.lowercase()
            (f.isFile && n.startsWith("takeout") && n.endsWith(".zip")) || (f.isDirectory && n.startsWith("takeout"))
        }.filter { it.absolutePath !in seen }.sortedBy { it.lastModified() }
    }
}
