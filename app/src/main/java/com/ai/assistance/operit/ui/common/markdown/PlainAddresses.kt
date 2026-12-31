package com.ai.assistance.operit.ui.common.markdown

import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import com.ai.assistance.operit.util.PathMapper
import java.io.File

/** The folder of the Orbit on screen, where the short paths it writes ("files/report.md") lead; null outside one. */
val LocalOrbitFolder = compositionLocalOf<File?> { null }

/**
 * Where the paths in a message lead on this phone. A path of the phone's storage or of this app's own folder is known
 * by its look. One of the Linux terminal ("/root/...", in [terminalRoot]) or a short one in [orbitFolder] could as well
 * be another computer's or a web address's, so it counts only when the file is there.
 */
internal data class LocalFilePaths(val packageName: String, val terminalRoot: File, val orbitFolder: File?) {
    /** Whether [address] of a link is a path rather than a web address. */
    fun isPath(address: String): Boolean {
        val path = address.replaceFirst(FILE_SCHEME, "")
        return path.length < address.length || STORAGE_PATH.containsMatchIn(path) || TERMINAL_PATH.containsMatchIn(path) ||
            (orbitFolder != null && SHORT_PATH.containsMatchIn(path))
    }

    /** The file or folder at [path], written plainly or as links write it; null when there is none. Reads the disk. */
    fun find(path: String): File? = placesOf(path).firstOrNull(File::exists)

    /** Whether something is at [path], as seen no more than a moment ago. */
    internal fun isThere(path: String): Boolean = placesOf(path).any(FilesSeen::exists)

    private fun placesOf(path: String): List<File> {
        val plain = path.replaceFirst(FILE_SCHEME, "")
        val spellings = if ('%' in plain) listOf(plain, Uri.decode(plain)) else listOf(plain)
        return spellings.mapNotNull { spelling ->
            when {
                !spelling.startsWith("/") -> orbitFolder?.let { inside(it, spelling) }
                TERMINAL_PATH.containsMatchIn(spelling) -> inside(terminalRoot, spelling)
                else -> File(spelling)
            }
        }
    }

    /** [path] in [root], or null when its ".." lead out of it. */
    private fun inside(root: File, path: String): File? = File(root, path).normalize().takeIf { it.startsWith(root) }

    /** Whether [path] is one of this phone by its look alone. */
    internal fun isSure(path: String): Boolean {
        val match = STORAGE_PATH.find(path) ?: return false
        return match.groupValues[1].let { it.isEmpty() || it == packageName }
    }
}

/** What was found lately: the end of a reply is laid out again with each word that arrives, and asks for the same files each time. */
private object FilesSeen {
    private const val KEPT_MS = 3_000L
    /** More than one [FileLooks] asks for, so its paths do not push each other out. */
    private const val MOST = 1024

    private class Look(val at: Long, val there: Boolean)

    private val looks = object : LinkedHashMap<File, Look>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<File, Look>?) = size > MOST
    }

    fun exists(file: File): Boolean {
        val now = System.nanoTime() / 1_000_000
        synchronized(looks) { looks[file]?.takeIf { now - it.at < KEPT_MS }?.let { return it.there } }
        val there = file.exists()
        synchronized(looks) { looks[file] = Look(now, there) }
        return there
    }
}

@Composable
internal fun rememberLocalFilePaths(): LocalFilePaths {
    val context = LocalContext.current
    val folder = LocalOrbitFolder.current
    return remember(context, folder) {
        LocalFilePaths(context.packageName, File(PathMapper.mapLinuxPath(context.applicationContext, "/")), folder)
    }
}

private const val STORAGE = """/(?:sdcard|mnt/sdcard|storage/emulated/\d+|storage/[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}|data/(?:data|user/\d+)/([A-Za-z0-9_.]+))"""
private const val TERMINAL = """/(?:root|home|tmp)/"""
private const val SHORT = """(?:files|workspace|memory|docs|tasks|skills)/"""

private val FILE_SCHEME = Regex("^file://", RegexOption.IGNORE_CASE)
private val STORAGE_PATH = Regex("^$STORAGE(?=/|$)")
private val TERMINAL_PATH = Regex("^$TERMINAL")
private val SHORT_PATH = Regex("^$SHORT")

// What ends an address in running text: a blank, a quote, a bracket of Chinese text or its punctuation.
private const val ENDS = """\s<>"'`|\\，。；：！？、（）【】「」『』《》“”‘’…"""
private val ADDRESS = Regex(
    "(?<![A-Za-z0-9_./~$%-])(?:" +
        "(https?://[A-Za-z0-9.:@%_-]+(?:[/?#][^$ENDS]*)?)|" +
        "((?:file://)?(?:$STORAGE/[^$ENDS*?]*|(?<![A-Za-z0-9]:)$TERMINAL[^$ENDS*?]+)|$SHORT[^$ENDS*?]+))",
)

/** "main.py:12" names a line, which is no part of the path. */
private val LINE_NUMBER = Regex(""":\d+(?::\d+)?$""")

/** "报告.pdf了": Chinese right after an ending is the sentence going on. */
private val AFTER_ENDING = Regex("""(?<=\.[A-Za-z0-9]{1,8})[^\x00-\x7F][^./]*$""")

/** Any path: one of the terminal or of the Orbit's folder counts only when its file is there, and so does a name with blanks. */
private val ANY_PATH = Regex("$STORAGE|$TERMINAL|$SHORT")

/**
 * The files looked for while one paragraph, list or table is laid out. Paths past the first [MOST] that need a look stay
 * plain words, so a long listing never holds up the chat.
 */
internal class FileLooks(val paths: LocalFilePaths) {
    private var left = MOST

    fun isThere(path: String): Boolean = left > 0 && run { left--; paths.isThere(path) }

    private companion object {
        const val MOST = 200
    }
}

/** Web addresses and paths of files on this phone that a message writes as plain words, so they can be tapped. */
internal object PlainAddresses {
    class Found(val start: Int, val end: Int, val address: String)

    /** Whether what [find] finds in [text] can change with the files on the phone. */
    fun changesWithFiles(text: CharSequence): Boolean = ANY_PATH.containsMatchIn(text)

    /** The addresses in [text], in order. [codes], its inline code pieces in order, each stand apart from the words around. */
    fun find(text: String, codes: List<IntRange>, looks: FileLooks): List<Found> {
        if ('/' !in text) return emptyList()
        val found = ArrayList<Found>()
        var at = 0
        for (code in codes) {
            scan(text, at, code.first, looks, found)
            val whole = whole(text.substring(code), looks)
            if (whole != null) found += Found(code.first, code.last + 1, whole)
            else scan(text, code.first, code.last + 1, looks, found)
            at = code.last + 1
        }
        scan(text, at, text.length, looks, found)
        return found
    }

    /** The address [code] is when it holds nothing else, or null. */
    fun only(code: String, paths: LocalFilePaths): String? = whole(code, FileLooks(paths))

    private fun whole(code: String, looks: FileLooks): String? {
        val text = code.trim()
        if ('/' !in text || '\n' in text) return null
        val match = ADDRESS.matchAt(text, 0) ?: return null
        val end = endOf(text, match)
        if (end == text.length) return text.takeIf { counts(match, it, looks) }
        // A name can have blanks and brackets; then the file must be there, as "/sdcard/a.txt | wc" starts like a path too.
        return text.takeIf { match.groupValues[1].isEmpty() && looks.isThere(it) }
    }

    private fun scan(text: String, from: Int, to: Int, looks: FileLooks, found: MutableList<Found>) {
        if (from >= to) return
        val part = if (from == 0 && to == text.length) text else text.substring(from, to)
        for (match in ADDRESS.findAll(part)) {
            val start = match.range.first
            val end = endOf(part, match)
            val address = part.substring(start, end)
            if (counts(match, address, looks)) found += Found(from + start, from + end, address)
        }
    }

    /** Where the address of [match] ends in [text], without what the sentence adds to it. */
    private fun endOf(text: String, match: MatchResult): Int {
        val start = match.range.first
        var end = trimmedEnd(text, start, match.range.last + 1)
        if (match.groupValues[1].isEmpty()) {
            LINE_NUMBER.find(text.substring(start, end))?.let { end = start + it.range.first }
            AFTER_ENDING.find(text.substring(start, end))?.let { end = start + it.range.first }
        }
        return end
    }

    /** A web address counts, and a path that looks like one of this phone; another only when its file is there. */
    private fun counts(match: MatchResult, address: String, looks: FileLooks): Boolean =
        match.groupValues[1].isNotEmpty() || looks.paths.isSure(address.replaceFirst(FILE_SCHEME, "")) || looks.isThere(address)

    /** [end] without the punctuation of the sentence: a full stop, or a ")" whose "(" is not in the address. */
    private fun trimmedEnd(text: String, start: Int, end: Int): Int {
        var closing = 0
        for (at in start until end) if (text[at] == ')') closing++ else if (text[at] == '(') closing--
        var at = end
        while (at > start) {
            when (text[at - 1]) {
                '.', ',', ';', ':', '!', '?', '*', '~', ']' -> at--
                ')' -> if (closing > 0) { closing--; at-- } else return at
                else -> return at
            }
        }
        return at
    }
}
