package com.ai.assistance.operit.features.orbit

import android.content.Context
import com.ai.assistance.operit.data.preferences.OrbitPreferences
import com.ai.assistance.operit.util.LocaleUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Orbit's own files besides SOUL.md, IDENTITY.md, user.md and memory.md, all inside its folder:
 * notes on people and groups (with an INDEX.md the app keeps), the daily log, the lessons book,
 * a few small settings files, and files/ for things made for the user. Deleting removes a file for
 * good: there is no trash.
 */
class OrbitFiles(private val root: File, englishProvider: () -> Boolean = { false }) {
    data class Entry(val path: String, val size: Long, val modifiedAt: Long, val title: String)
    /** The Library's kinds of file. */
    enum class Kind { IMAGE, AUDIO, DOCUMENT, OTHER }

    private val mutex = locks.computeIfAbsent(root.absolutePath) { Mutex() }
    // Read on first use, which is always inside io(), so the UI never blocks on the setting.
    private val english by lazy(englishProvider)

    private suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) { mutex.withLock { block() } }

    fun fileFor(path: String): File {
        val p = normalize(path)
        require(allowed(p)) { notOrbitFile(path, p) }
        return inside(File(root, p))
    }

    /**
     * Whether [path] is one of the user's own documents: anything under files/, or reached through a
     * link into it, whether the link is the file or a folder above it (a delete or rewrite changes the
     * entry in that real folder). Of files/ only the [hooks] scripts tasks registered are Orbit's own,
     * and only as the very file at that place. Unknown counts as a document, so it is left alone.
     */
    fun isUserDocument(path: String, hooks: Set<String> = emptySet()): Boolean = runCatching {
        val p = normalize(path)
        val documents = File(root, "files").canonicalFile.toPath()
        val file = File(root, p)
        val target = file.canonicalFile.toPath()
        val folder = file.parentFile.canonicalFile.toPath()
        if (p in hooks && target == documents.resolve(p.removePrefix("files/"))) return@runCatching false
        p.startsWith("files/") || target.startsWith(documents) || folder.startsWith(documents)
    }.getOrDefault(true)

    /**
     * The text the editor opens, read once under the lock: a file not there yet opens as its template;
     * one too big or not UTF-8 fails, so text decoded wrongly can never be saved back over it.
     */
    suspend fun readForEditor(path: String): String = io {
        val p = normalize(path)
        require(allowed(p)) { notOrbitFile(path, p) }
        val f = inside(File(root, p))
        if (!f.isFile) return@io template(p) ?: error("No such file: $p")
        OrbitTextFiles.readEditable(f) ?: throw java.io.IOException("$p is too big or not UTF-8 to edit here")
    }

    /**
     * Refuses a file that a link would take outside Orbit's folder: checks the file if it exists,
     * otherwise the nearest folder above it that does, so a linked folder is caught too.
     * Sent chat copies (sent/) are only reachable with [sent], and only through a real sent/ folder,
     * so no link can let the file tools change what was already sent.
     */
    private fun inside(f: File, sent: Boolean = false): File {
        root.mkdirs()
        var probe: File? = f
        // A dangling link counts as existing, so toRealPath below fails on it instead of skipping it.
        while (probe != null && !Files.exists(probe.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) probe = probe.parentFile
        // toRealPath resolves links on every platform (canonicalFile does not on all of them).
        val base = root.toPath().toRealPath()
        val real = probe?.let { runCatching { it.toPath().toRealPath() }.getOrNull() }
        require(real != null && real.startsWith(base)) { "Not one of Orbit's files" }
        val sentBase = base.resolve(SENT)
        if (sent) {
            require(!Files.isSymbolicLink(File(root, SENT).toPath()) && real.startsWith(sentBase)) { "Not a sent copy" }
        } else {
            require(!real.startsWith(sentBase)) { "Not one of Orbit's files" }
        }
        return f
    }

    /**
     * Where [f] really is, as a short path: its folder with links resolved, then its own name (a link
     * there is deleted itself, not what it points to). Deleting checks this, so a linked folder under
     * files/ cannot reach Orbit's own data.
     */
    private fun realShortPath(f: File): String {
        val base = root.toPath().toRealPath()
        val parent = checkNotNull(f.parentFile) { "Not one of Orbit's files" }.toPath().toRealPath()
        require(parent.startsWith(base)) { "Not one of Orbit's files" }
        return base.relativize(parent.resolve(f.name)).toString().replace('\\', '/')
    }

    /**
     * Deletes a folder without following links inside it. Returns how many files (and links) went.
     * Stops part way, keeping what is left, once [alive] says the caller is gone.
     */
    private fun deleteTree(dir: File, alive: () -> Boolean = { true }): Int {
        val start = dir.toPath()
        if (!Files.exists(start, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return 0
        if (Files.isSymbolicLink(start)) { Files.delete(start); return 1 }
        var count = 0
        Files.walkFileTree(start, object : java.nio.file.SimpleFileVisitor<java.nio.file.Path>() {
            override fun preVisitDirectory(d: java.nio.file.Path, attrs: java.nio.file.attribute.BasicFileAttributes) =
                if (alive()) java.nio.file.FileVisitResult.CONTINUE else java.nio.file.FileVisitResult.TERMINATE
            override fun visitFile(file: java.nio.file.Path, attrs: java.nio.file.attribute.BasicFileAttributes) =
                if (!alive()) java.nio.file.FileVisitResult.TERMINATE
                else java.nio.file.FileVisitResult.CONTINUE.also { Files.delete(file); count++ }
            override fun postVisitDirectory(d: java.nio.file.Path, e: java.io.IOException?) =
                java.nio.file.FileVisitResult.CONTINUE.also { Files.delete(d) }
        })
        return count
    }

    /** Removes the trash folder older versions kept, so nothing deleted lingers in it. */
    suspend fun dropOldTrash() = io {
        val old = File(root, OLD_TRASH)
        if (Files.exists(old.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) deleteTree(old)
        Unit
    }

    /** Resolves an existing [root] once without creating it (read-only listings never recreate a deleted Orbit). */
    private fun resolveExistingBase(): Pair<java.nio.file.Path, java.nio.file.Path>? {
        val base = runCatching { root.toPath().toRealPath() }.getOrNull() ?: return null
        return base to base.resolve(SENT)
    }

    private fun isPathInside(f: File, base: java.nio.file.Path, sentBase: java.nio.file.Path): Boolean {
        val real = runCatching { f.toPath().toRealPath() }.getOrNull() ?: return false
        return real.startsWith(base) && !real.startsWith(sentBase)
    }

    /**
     * Verifies [f]'s resolved target stays inside [base] (and outside [sentBase]), then reads
     * metadata and optional title directly from that resolved path in one stat pass.
     */
    private fun entryIfInside(
        p: String,
        f: File,
        base: java.nio.file.Path,
        sentBase: java.nio.file.Path,
        titles: Boolean,
    ): Entry? {
        val real = runCatching { f.toPath().toRealPath() }.getOrNull() ?: return null
        if (!real.startsWith(base) || real.startsWith(sentBase)) return null
        val attrs = runCatching {
            Files.readAttributes(real, java.nio.file.attribute.BasicFileAttributes::class.java)
        }.getOrNull() ?: return null
        if (!attrs.isRegularFile) return null
        val size = attrs.size()
        val modifiedAt = attrs.lastModifiedTime().toMillis()
        val title = if (titles && isText(p) && size < 64_000) {
            runCatching { real.toFile().useLines { titleOf(it, f.nameWithoutExtension) } }.getOrDefault(f.name)
        } else f.name
        return Entry(p, size, modifiedAt, title)
    }

    /**
     * Every file, including the fixed files that are still empty templates (size -1). With
     * [includeReview], also the nightly reviews (dreams/) and the alignment state the review keeps.
     * Without [titles], each title is just the file name, so no file is opened (a list of names only).
     */
    suspend fun list(includeReview: Boolean = false, titles: Boolean = true): List<Entry> = io {
        val resolved = resolveExistingBase()
        val found = mutableListOf<Entry>()
        if (resolved == null) {
            SINGLE.forEach { p -> found += Entry(p, -1, 0, p) }
            if (includeReview) ALIGNMENT_DATA.forEach { p -> found += Entry(p, -1, 0, p) }
            return@io found
        }
        val (base, sentBase) = resolved
        fun addSingle(p: String) {
            val f = File(root, p)
            if (!f.isFile) {
                found += Entry(p, -1, 0, p)
                return
            }
            entryIfInside(p, f, base, sentBase, titles)?.let { found += it }
        }
        SINGLE.forEach(::addSingle)
        if (includeReview) {
            ALIGNMENT_DATA.forEach(::addSingle)
            File(root, "dreams").listFiles()?.forEach { f ->
                val p = "dreams/${f.name}"
                if (DREAM.matches(p)) entryIfInside(p, f, base, sentBase, titles)?.let { found += it }
            }
        }
        found += peopleLocked(base, sentBase, titles)
        File(root, "memory").listFiles()?.forEach { f ->
            val p = "memory/${f.name}"
            if (DAILY.matches(p)) entryIfInside(p, f, base, sentBase, titles)?.let { found += it }
        }
        val filesRoot = File(root, "files")
        if (filesRoot.isDirectory) {
            filesRoot.walkTopDown().maxDepth(4)
                .onEnter { dir -> dir == filesRoot || !dir.name.startsWith(".") }
                .forEach { f ->
                    if (f == filesRoot || f.name.startsWith(".")) return@forEach
                    val p = "files/" + f.relativeTo(filesRoot).invariantSeparatorsPath
                    if (FILES.matches(p) && p.split('/').none { it.startsWith(".") }) {
                        entryIfInside(p, f, base, sentBase, titles)?.let { found += it }
                    }
                }
        }
        // Re-check resolved paths before returning so a directory replaced during the scan cannot leak entries.
        found.filter { it.size < 0 || isPathInside(File(root, it.path), base, sentBase) }
    }

    /** Only the person and circle notes (and their indexes), without walking the rest of the folder. */
    suspend fun listPeople(): List<Entry> = io {
        val (base, sentBase) = resolveExistingBase() ?: return@io emptyList()
        peopleLocked(base, sentBase, titles = true).filter { isPathInside(File(root, it.path), base, sentBase) }
    }

    private fun peopleLocked(
        base: java.nio.file.Path,
        sentBase: java.nio.file.Path,
        titles: Boolean = true,
    ): List<Entry> = listOf("memory/people", "memory/groups").flatMap { dir ->
        File(root, dir).listFiles()?.mapNotNull { f ->
            if (!f.name.endsWith(".md")) return@mapNotNull null
            entryIfInside("$dir/${f.name}", f, base, sentBase, titles)
        }.orEmpty()
    }

    suspend fun read(path: String): String = io {
        val p = normalize(path)
        // user.md and memory.md are kept by the memory tools; reading them here is harmless and saves a dead end.
        CORE_READABLE[p.lowercase()]?.let { real ->
            val f = inside(File(root, real))
            return@io if (f.isFile) f.readText() else ""
        }
        require(allowed(p) || DOCS.matches(p)) { notOrbitFile(path, p) }
        val f = inside(File(root, p))
        if (!f.isFile) return@io template(p) ?: error("No such file: $p")
        require(isText(p)) { "Not a text file: $p" }
        require(f.length() <= MAX_TEXT * 4L) { "File is too large to read" }
        f.readText()
    }

    /** The text of one of Orbit's text files as stored, or null when it does not exist yet. */
    suspend fun readStored(path: String): String? = io {
        val p = normalize(path)
        require(allowed(p) && isText(p)) { "Not one of Orbit's text files: $path" }
        val f = File(root, p)
        if (!f.isFile) return@io null
        require(inside(f).length() <= MAX_TEXT * 4L) { "File is too large to read" }
        f.readText()
    }

    /**
     * The start of the lessons book, enough for [lessonsForPrompt] to tell whether it is over the
     * size every chat carries; a book of any size is read only this far, so it is never left out.
     */
    suspend fun lessonsHead(): String = io {
        val f = inside(File(root, LESSONS))
        if (f.isFile) readHead(f, LESSONS_HEAD_CHARS) else template(LESSONS).orEmpty()
    }

    /** Library pins: files/ paths the user keeps at the top of the Library, newest pin first. */
    suspend fun pins(): List<String> = io { readPins() }

    suspend fun setPinned(path: String, pinned: Boolean) = io {
        val p = normalize(path)
        require(FILES.matches(p)) { "Only files Orbit made can be pinned" }
        val next = readPins().filterNot { it == p }.let { if (pinned) listOf(p) + it else it }.take(100)
        atomic(File(root, PINS), org.json.JSONArray(next).toString())
    }

    private fun readPins(): List<String> {
        val f = File(root, PINS)
        if (!f.isFile || runCatching { inside(f) }.isFailure) return emptyList()
        return runCatching {
            val array = org.json.JSONArray(f.readText())
            (0 until array.length()).map { array.getString(it) }.filter { FILES.matches(it) }
        }.getOrDefault(emptyList())
    }

    /**
     * One change to a file: its path, its text before (null when it was new, or too big to compare)
     * and after, and whether the file was there before.
     */
    class Written(
        val path: String,
        val before: String?,
        val after: String,
        val appendedLines: Int = 0,
        val existed: Boolean = before != null,
    )

    suspend fun write(path: String, text: String): Written = io { writeNow(path, text) }

    private fun writeNow(path: String, text: String): Written {
        val p = writable(path)
        require(text.length <= MAX_TEXT) { "Text is longer than $MAX_TEXT characters" }
        val f = File(root, p)
        val existed = f.isFile
        // Only a text the size Orbit can write is read back to compare.
        val before = if (existed && inside(f).length() <= MAX_TEXT * 4L) f.readText() else null
        checkPromptCap(p, before, text)
        atomic(f, text)
        afterChange(p)
        return Written(p, before, text, existed = existed)
    }

    /** The newest nightly review, dreams/YYYY-MM-DD.md, or null before the first one. */
    suspend fun latestDream(): String? = io {
        File(root, "dreams").listFiles()?.map { "dreams/${it.name}" }
            ?.filter { DREAM.matches(it) && runCatching { inside(File(root, it)) }.isSuccess }?.maxOrNull()
    }

    suspend fun append(path: String, text: String): Written = io {
        val p = writable(path)
        appendLocked(p, text)
    }

    /**
     * Applies a reviewed rewrite only if the file still holds [before] (a missing file counts as its
     * template or empty), so a background review never overwrites an edit made after it read the file.
     * Already holding [after] counts as done, which lets an interrupted apply be retried.
     */
    suspend fun writeIfUnchanged(path: String, before: String, after: String, strict: Boolean = false): Written = io {
        val p = writable(path)
        require(after.length <= MAX_TEXT) { "Text is longer than $MAX_TEXT characters" }
        // The editor saves only what it can open again.
        require(!strict || after.toByteArray(Charsets.UTF_8).size <= OrbitTextFiles.EDIT_MAX_BYTES) {
            "Text is bigger than ${OrbitTextFiles.EDIT_MAX_BYTES} bytes, the most the editor opens"
        }
        val f = File(root, p)
        val existed = f.isFile
        // [strict] for the editor: a file no longer small UTF-8 counts as changed, never decoded loosely.
        val current = when {
            !existed -> ""
            strict -> OrbitTextFiles.readEditable(inside(f)) ?: throw ChangedMeanwhile(p)
            else -> inside(f).readText()
        }
        // An apply interrupted after the write but before the index update finishes that here.
        if (current == after) return@io Written(p, current, after, existed = existed).also { afterChange(p) }
        if (current != before && !(!existed && before == template(p).orEmpty())) throw ChangedMeanwhile(p)
        checkPromptCap(p, if (existed) current else null, after)
        atomic(f, after)
        afterChange(p)
        Written(p, if (existed) current else null, after, existed = existed)
    }

    /** The file is no longer what the writer read; nothing was written. */
    class ChangedMeanwhile(path: String) : IllegalStateException("$path changed after it was read; read it again")

    /** Appends [text] unless the file already holds it as whole lines, so a retried apply adds it once. */
    suspend fun appendOnce(path: String, text: String): Written = io {
        val p = writable(path)
        val f = File(root, p)
        val current = if (f.isFile) inside(f).readText() else template(p).orEmpty()
        val lines = text.trim().lines().map { it.trim() }
        val held = current.lines().map { it.trim() }
        if (lines.isNotEmpty() && java.util.Collections.indexOfSubList(held, lines) >= 0)
            Written(p, current, current, existed = f.isFile)
        else appendLocked(p, text)
    }

    /** Adds one line to today's (or [time]'s) daily log, memory/YYYY-MM-DD.md. */
    suspend fun appendDaily(line: String, time: Long = System.currentTimeMillis()): Written = io {
        val day = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(time))
        val clock = SimpleDateFormat("HH:mm", Locale.US).format(Date(time))
        val p = "memory/$day.md"
        val f = File(root, p)
        val existed = f.isFile
        if (!existed) atomic(f, "# $day\n")
        val w = appendLocked(p, "- $clock ${line.replace(Regex("\\s+"), " ").trim().take(MAX_DAILY_LINE)}")
        if (existed) w else Written(p, null, w.after, w.appendedLines, existed = false)
    }

    private fun appendLocked(p: String, text: String): Written {
        val f = File(root, p)
        val existed = f.isFile
        val old = if (existed) inside(f).readText() else template(p).orEmpty()
        val next = old.trimEnd() + "\n" + text.trim() + "\n"
        require(next.length <= MAX_TEXT) { "The file is full; tidy it up with write first" }
        val after = next.trimStart('\n')
        checkPromptCap(p, if (existed) old else null, after)
        atomic(f, after)
        afterChange(p)
        val added = text.trim().let { if (it.isEmpty()) 0 else it.lines().size }
        return Written(p, if (existed) old else null, after, added)
    }

    /** Deletes a file for good. Returns its short path. */
    suspend fun delete(path: String): String = io { deleteNow(path) }

    private fun deleteNow(path: String): String {
        val p = normalize(path)
        require((allowed(p) && !isIndex(p)) || isWorkspace(p)) { "This file cannot be deleted: $path" }
        val f = inside(File(root, p))
        require(f.isFile) { "No such file: $p" }
        val real = realShortPath(f)
        require((allowed(real) && !isIndex(real)) || isWorkspace(real)) { "This file cannot be deleted: $path" }
        Files.delete(f.toPath())
        // A voice message's kept words go with it.
        OrbitVoiceText.forget(f, root)
        afterChange(real)
        return p
    }

    /**
     * Deletes a folder under files/ or workspace/ for good, without following links inside it. A folder that is
     * not empty is deleted only with [recursive]. Returns how many files were in it. A workspace/ folder
     * (maybe a big cloned repository) is deleted outside the lock the notes share, and stops when cancelled.
     */
    suspend fun deleteFolder(path: String, recursive: Boolean): Int {
        val p = normalize(path).trimEnd('/')
        return if (isWorkspace(p)) {
            withContext(Dispatchers.IO) {
                val job = coroutineContext
                deleteFolderNow(p, path, recursive) { job.isActive }.also { job.ensureActive() }
            }
        } else {
            io { deleteFolderNow(p, path, recursive) { true } }
        }
    }

    private fun deleteFolderNow(p: String, path: String, recursive: Boolean, alive: () -> Boolean): Int {
        fun deletable(s: String) = s.startsWith("files/") || isWorkspace(s)
        require(deletable(p)) { "Only folders under files/ or workspace/ can be deleted: $path" }
        val dir = inside(File(root, p))
        require(!Files.isSymbolicLink(dir.toPath()) && dir.isDirectory) { "No such folder: $p" }
        val real = realShortPath(dir)
        require(deletable(real)) { "Only folders under files/ or workspace/ can be deleted: $path" }
        // The lock was picked by the path given; a link from files/ into workspace/ (or back) must not change it.
        require(isWorkspace(real) == isWorkspace(p)) {
            "$p is reached through a link into ${if (isWorkspace(real)) "workspace/" else "files/"}. " +
                "Nothing was deleted. Delete it by its real path: ${File(root, real).absolutePath}"
        }
        if (recursive) {
            try {
                return deleteTree(dir, alive)
            } finally {
                // Words shown for the voice messages in it go too, even when only some were deleted.
                OrbitVoiceText.forgetFolder(real)
            }
        }
        // The file system refuses a folder that is not empty, even one that just got a file.
        try {
            Files.delete(dir.toPath())
        } catch (e: java.nio.file.DirectoryNotEmptyException) {
            throw IllegalArgumentException(
                "$p is not empty. Nothing was deleted. Pass recursive=true to delete the folder and everything in it.")
        }
        return 0
    }

    /**
     * Copies a file under files/ into sent/<stamp>/ so what was sent in the chat never changes,
     * the way a sent message stays as it was. Returns the copy's path, kept out of the Library.
     * The copy is made beside the folder and moved in whole. Old copies go by the same rules as
     * the Library ([cleanup]): only with automatic deleting on, and never the newest 100, so a few
     * big videos sent one after another all stay in the chat.
     */
    suspend fun snapshotForChat(path: String, cleanup: OrbitUploads.Cleanup): String = io {
        val p = normalize(path)
        require(p.startsWith("files/") && FILES.matches(p)) { "Only files under files/ can be sent" }
        val source = inside(File(root, p))
        require(source.isFile) { "No such file: $p" }
        require(source.length() <= MAX_SEND_BYTES) {
            "$p is ${source.length() / 1024 / 1024} MB; a file sent in the chat can be at most ${MAX_SEND_BYTES / 1024 / 1024} MB"
        }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + "-" +
            UUID.randomUUID().toString().take(8)
        val copy = "$SENT/$stamp/${source.name}"
        require(SENT_PATH.matches(copy)) { "File name is too long: $p" }
        val sentRoot = File(root, SENT)
        if (!Files.exists(sentRoot.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) sentRoot.mkdirs()
        val target = inside(File(root, copy), sent = true)
        val folder = checkNotNull(target.parentFile)
        // Leftovers from a copy the app was closed in the middle of.
        sentRoot.listFiles()?.filter { it.name.startsWith(".copy-") }?.forEach { deleteTree(it) }
        val incoming = File(sentRoot, ".copy-$stamp")
        try {
            check(incoming.mkdirs()) { "Could not make the copy" }
            Files.copy(source.toPath(), File(incoming, source.name).toPath(), StandardCopyOption.REPLACE_EXISTING)
            Files.move(incoming.toPath(), folder.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } finally {
            deleteTree(incoming)
        }
        trimSent(sentRoot, keep = folder.name, cleanup)
        copy
    }

    /** Deletes the oldest sent copies [cleanup] lets go; [keep] (the newest) always stays. */
    private fun trimSent(sentRoot: File, keep: String, cleanup: OrbitUploads.Cleanup) {
        // Folder names start with the second they were made; within one second the folder's own
        // time tells which came first.
        val folders = sentRoot.listFiles()
            ?.filter { SENT_FOLDER.matches(it.name) && !Files.isSymbolicLink(it.toPath()) }
            ?.sortedWith(compareBy<File>({ it.name.take(SECOND_PREFIX) }, { it.lastModified() }, { it.name })).orEmpty()
        val sizes = folders.associateWith { folder -> folder.listFiles()?.filter { it.isFile }?.sumOf { it.length() } ?: 0L }
        val doomed = cleanup.toDelete(folders) { sizes.getValue(it) }
        // Copies made in the same second as the oldest one kept are kept too, in case their order is off.
        val boundary = folders.getOrNull(doomed.size)?.name?.take(SECOND_PREFIX)
        doomed.filter { it.name != keep && it.name.take(SECOND_PREFIX) != boundary }.forEach { deleteTree(it) }
    }

    /** A file a chat card points at: one in files/ (older cards) or a sent copy in sent/. */
    fun chatFile(path: String): File? = runCatching {
        val p = normalize(path)
        when {
            SENT_PATH.matches(p) -> inside(File(root, p), sent = true)
            p.startsWith("files/") -> fileFor(p)
            else -> null
        }?.takeIf { it.isFile }
    }.onFailure { com.ai.assistance.operit.util.AppLogger.w("OrbitFiles", "Chat file not readable: ${it.javaClass.simpleName}") }
        .getOrNull()

    /**
     * How many files and bytes are under files/ (what Orbit made), sent/ (copies sent in the chat) and
     * workspace/, and [totalBytes], every file in the Orbit's folder (notes, memory, skills, the Library,
     * leftovers of a copy cut short), what it really takes on the phone.
     */
    data class Usage(
        val madeFiles: Int, val madeBytes: Long, val sentFiles: Int, val sentBytes: Long,
        val workFiles: Int, val workBytes: Long, val totalBytes: Long,
    )

    /**
     * Files and bytes under [dir], links never followed. [hidden] counts dot files too; [alive]
     * stops the walk part way once the caller is gone; folders in [skip] are left out.
     */
    private fun count(
        dir: File, hidden: Boolean = false, skip: Set<java.nio.file.Path> = emptySet(), alive: () -> Boolean = { true },
    ): Pair<Int, Long> {
        if (!Files.isDirectory(dir.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) return 0 to 0L
        var files = 0
        var bytes = 0L
        Files.walkFileTree(dir.toPath(), object : java.nio.file.SimpleFileVisitor<java.nio.file.Path>() {
            override fun preVisitDirectory(d: java.nio.file.Path, attrs: java.nio.file.attribute.BasicFileAttributes) =
                when {
                    !alive() -> java.nio.file.FileVisitResult.TERMINATE
                    d in skip -> java.nio.file.FileVisitResult.SKIP_SUBTREE
                    else -> java.nio.file.FileVisitResult.CONTINUE
                }
            override fun visitFile(file: java.nio.file.Path, attrs: java.nio.file.attribute.BasicFileAttributes): java.nio.file.FileVisitResult {
                if (!alive()) return java.nio.file.FileVisitResult.TERMINATE
                if (attrs.isRegularFile && (hidden || !file.fileName.toString().startsWith("."))) { files++; bytes += attrs.size() }
                return java.nio.file.FileVisitResult.CONTINUE
            }
            override fun visitFileFailed(file: java.nio.file.Path, exc: java.io.IOException) =
                java.nio.file.FileVisitResult.CONTINUE
        })
        return files to bytes
    }

    suspend fun usage(): Usage {
        val (made, sent) = io { count(File(root, "files")) to count(File(root, SENT)) }
        // workspace/ can hold big repositories; it and the rest are counted outside the lock the notes
        // share, every file (dot files included, they take space too), and stopped when the page is left.
        val (work, rest) = withContext(Dispatchers.IO) {
            val job = coroutineContext
            val work = count(File(root, WORKSPACE), hidden = true) { job.isActive }
            val rest = count(root, hidden = true, skip = setOf(File(root, WORKSPACE).toPath())) { job.isActive }
            job.ensureActive()
            work to rest
        }
        return Usage(made.first, made.second, sent.first, sent.second, work.first, work.second, work.second + rest.second)
    }

    /** Saves a binary file under files/, keeping an existing one by adding a number to the name. */
    /**
     * Saves [input] as a new file under files/. [voiceText], for a voice message in files/voice/,
     * is kept as its words (see [OrbitVoiceText]) under the same lock, so they always name this very recording.
     */
    suspend fun saveBytes(
        path: String,
        input: InputStream,
        maxBytes: Long = MAX_FILE_BYTES,
        voiceText: String? = null,
    ): Entry = io {
        var p = normalize(path)
        require(p.startsWith("files/") && FILES.matches(p)) { "Only files/ takes new files: $path" }
        val folder = p.substringBeforeLast('/')
        val name = p.substringAfterLast('/')
        val base = "$folder/" + name.substringBeforeLast('.', name).take(100)
        val ext = name.substringAfterLast('.', "").let { if (it.isEmpty()) "" else ".$it" }
        var n = 2
        while (File(root, p).exists()) p = "$base-${n++}$ext"
        require(FILES.matches(p)) { "File name is too long: $path" }
        val target = inside(File(root, p))
        target.parentFile?.mkdirs()
        val temporary = File.createTempFile(".file-", ".tmp", target.parentFile)
        val digest = voiceText?.let { OrbitVoiceText.digest() }
        try {
            temporary.outputStream().use { out ->
                val buffer = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    require(total <= maxBytes) { "File is larger than ${maxBytes / 1024 / 1024} MB" }
                    out.write(buffer, 0, count)
                    digest?.update(buffer, 0, count)
                }
            }
            Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } finally {
            temporary.delete()
        }
        if (voiceText != null && digest != null && p.startsWith("files/voice/")) OrbitVoiceText.save(target, voiceText, root, digest)
        entry(p, target)
    }

    /**
     * Writes the template of each notebook and review file that does not exist yet, so the app's own
     * file tools (read_file, edit_file) find a file with its sections in place.
     */
    suspend fun ensureTemplates() = io {
        // workspace/ is there from the start, so Orbit and the user both see where work goes.
        runCatching {
            val work = File(root, WORKSPACE)
            if (!Files.exists(work.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) { inside(work); work.mkdirs() }
        }
        runCatching { retireTimezones() }
        (SINGLE + ALIGNMENT_DATA).forEach { p ->
            runCatching {
                val f = File(root, p)
                // CREATE_NEW: if write_file made the file meanwhile, it stays; the template is only for a missing one.
                if (!Files.exists(f.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) template(p)?.let { text ->
                    inside(f)
                    f.parentFile?.mkdirs()
                    Files.write(f.toPath(), text.toByteArray(), java.nio.file.StandardOpenOption.CREATE_NEW)
                }
            }
        }
    }

    /**
     * Older versions kept a timezones.yaml beside the notebooks. Still the empty template, it goes;
     * with anything written in it, it moves to files/ (never over a file already there), so nothing
     * the user or Orbit wrote is lost. A link is left alone, and nothing is touched through a linked
     * Orbit folder, folder of all Orbits or files/ folder.
     */
    private fun retireTimezones() {
        val noLinks = java.nio.file.LinkOption.NOFOLLOW_LINKS
        if (!realFolder()) return
        val old = File(root, OLD_TIMEZONES)
        if (!Files.isRegularFile(old.toPath(), noLinks)) return
        inside(old)
        val text = if (old.length() <= 64 * 1024) old.readText() else null
        if (text != null && (text.isBlank() || spacesFolded(text) in OLD_TIMEZONES_TEMPLATES)) {
            Files.delete(old.toPath())
            return
        }
        val dir = File(root, "files")
        if (Files.exists(dir.toPath(), noLinks) && !Files.isDirectory(dir.toPath(), noLinks)) return
        val target = generateSequence(1) { it + 1 }
            .map { File(dir, if (it == 1) "timezones.yaml" else "timezones-$it.yaml") }
            .first { !Files.exists(it.toPath(), noLinks) }
        dir.mkdirs()
        inside(target)
        Files.move(old.toPath(), target.toPath())
    }

    /**
     * DEVICES.md as every chat carries it: only its start is read, so a big file costs little. A
     * link, or a linked Orbit folder, is not followed: no other file goes into every chat.
     */
    suspend fun devicesHead(): String = io {
        val f = File(root, DEVICES)
        if (!realFolder() || !Files.isRegularFile(f.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) return@io ""
        readHead(inside(f), MAX_DEVICES_PROMPT + 1)
    }

    /** Whether the Orbit folder and the folder of all Orbits are real folders, not links. */
    private fun realFolder(): Boolean =
        Files.isDirectory(root.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS) &&
            root.parentFile?.let { Files.isSymbolicLink(it.toPath()) } == false

    /** After the app's own file tools changed [path] (a short path): updates what the app keeps from it. */
    suspend fun changedOutside(path: String) = io {
        runCatching { normalize(path) }.getOrNull()?.takeIf(::isPeopleNote)?.let(::afterChange)
    }

    /**
     * Makes tasks/ hold exactly [copies] (file name to text), the read-only copies of the unfinished
     * tasks ([OrbitTaskFiles]). Only copies the app wrote are removed, anything else there stays; an
     * unchanged copy is not rewritten, and the folder goes once it is empty. A name already taken by
     * something else (the user's own file) puts the copy beside it as "<name>-task.md" (then -task-2.md
     * and on). A copy is known by [TASK_COPY_MARK] in a data block at its top. A linked tasks/
     * is left alone, and an Orbit folder that is gone (deleted meanwhile) is not made again. A file that
     * cannot be handled goes to [failed] and does not stop the others. True when a file was written or removed.
     *
     * [known] is what the last call left in place under each name (see [settled]): a copy whose text is
     * the same and whose file is still that same file, untouched since (same identity, time and size),
     * is not read again, so many unchanged copies cost little; any other is checked in full as usual.
     * [settled] collects, by name, the copies in place under their own name after this call.
     */
    suspend fun syncTaskCopies(
        copies: Map<String, String>,
        known: Map<String, TaskCopyStamp> = emptyMap(),
        settled: MutableMap<String, TaskCopyStamp>? = null,
        failed: (String, Exception) -> Unit = { _, _ -> },
    ): Boolean = io {
        val noLinks = java.nio.file.LinkOption.NOFOLLOW_LINKS
        // A linked Orbit folder (or folder of all Orbits) could lead anywhere; nothing is written through it.
        if (!Files.isDirectory(root.toPath(), noLinks) ||
            root.parentFile?.let { Files.isSymbolicLink(it.toPath()) } != false) return@io false
        val dir = File(root, TASKS)
        val there = Files.exists(dir.toPath(), noLinks)
        if (!there && copies.isEmpty()) return@io false
        if (there && !Files.isDirectory(dir.toPath(), noLinks)) return@io false
        inside(dir)
        // The stamp of the plain file now at [name], or null when there is none.
        fun stampOf(name: String, digest: String): TaskCopyStamp? {
            val attrs = runCatching {
                Files.readAttributes(File(dir, name).toPath(), java.nio.file.attribute.BasicFileAttributes::class.java, noLinks)
            }.getOrNull() ?: return null
            if (!attrs.isRegularFile) return null
            return TaskCopyStamp(digest, attrs.size(), attrs.lastModifiedTime().to(java.util.concurrent.TimeUnit.NANOSECONDS),
                attrs.fileKey()?.toString())
        }
        val digests = copies.mapValues { (_, text) -> taskCopyDigest(text) }
        // A copy left as it was last time, in the same untouched file, is not read again.
        fun unchanged(name: String): Boolean {
            val stamp = known[name]?.takeIf { there && it.digest == digests[name] && it.key != null } ?: return false
            return stampOf(name, stamp.digest) == stamp
        }
        var changed = false
        // Read only as far as the copy's data block and heading.
        fun isCopy(f: File) = Files.isRegularFile(f.toPath(), noLinks) && isTaskCopy(readHead(f, TASK_COPY_HEAD))
        // Something there that is not a copy (or cannot be read to tell) is kept.
        fun taken(f: File) = Files.exists(f.toPath(), noLinks) && !Files.isSymbolicLink(f.toPath()) &&
            !runCatching { isCopy(f) }.getOrDefault(false)
        val placed = LinkedHashMap<String, String>()
        val kept = HashMap<String, TaskCopyStamp>()
        copies.forEach { (name, text) ->
            // Another copy never takes a name in [copies], so this one's own name is still free for it.
            if (runCatching { unchanged(name) }.getOrDefault(false)) {
                placed[name] = text
                kept[name] = known.getValue(name)
                return@forEach
            }
            val stem = name.removeSuffix(".md")
            val names = sequenceOf(name, "$stem-task.md") + (2..20).asSequence().map { "$stem-task-$it.md" }
            // The first name free for a copy; when none is, the first, which then reports why.
            placed[names.firstOrNull { it !in placed && (it == name || it !in copies) && !taken(File(dir, it)) } ?: name] = text
        }
        dir.listFiles()?.forEach { f ->
            if (f.name in placed || !f.name.endsWith(".md")) return@forEach
            try {
                if (isCopy(f)) { Files.delete(f.toPath()); changed = true }
            } catch (e: Exception) {
                failed(f.name, e)
            }
        }
        placed.forEach { (name, text) ->
            kept[name]?.let {
                settled?.put(name, it)
                return@forEach
            }
            val f = File(dir, name)
            try {
                // A link in its place is replaced, never written through.
                if (Files.isSymbolicLink(f.toPath())) { Files.delete(f.toPath()); changed = true }
                check(!taken(f)) { "$TASKS/$name is not a task copy; left as it is" }
                val bytes = text.toByteArray()
                val digest = digests[name]
                // Stamped before and after the file is read, so a file swapped meanwhile is never remembered.
                fun holds(): TaskCopyStamp? {
                    val before = digest?.let { stampOf(name, it) }
                    val ok = Files.isRegularFile(f.toPath(), noLinks) && Files.size(f.toPath()) == bytes.size.toLong() &&
                        Files.readAllBytes(f.toPath()).contentEquals(bytes)
                    return if (ok) before?.takeIf { it == stampOf(name, it.digest) } ?: NOT_STAMPED else null
                }
                var stamp = holds()
                if (stamp == null) {
                    atomic(f, text)
                    changed = true
                    stamp = holds()
                }
                if (copies[name] == text && stamp != null && stamp !== NOT_STAMPED) settled?.put(name, stamp)
            } catch (e: Exception) {
                failed(name, e)
            }
        }
        // Not empty (something else was put there): it stays.
        if (copies.isEmpty() && runCatching { Files.delete(dir.toPath()) }.isSuccess) changed = true
        changed
    }

    private fun writable(path: String): String {
        val p = normalize(path)
        require(allowed(p)) { notOrbitFile(path, p) }
        require(!isIndex(p)) { "INDEX.md is kept by the app; write the person or group file instead" }
        require(isText(p)) { "Only text files can be written: $p" }
        return p
    }

    private fun afterChange(p: String) {
        val dir = p.substringBeforeLast('/', "")
        if (dir == "memory/people" || dir == "memory/groups") rebuildIndex(dir)
    }

    /** A file as a tool read it before editing it: its text, or null when it was not there. */
    class AsRead(val text: String?)

    /**
     * For the app's file tools writing [path] directly: runs [write] (which puts [text] in the file, or
     * appends it with [append]) under the lock these notes share, so no review writes in between, and
     * only when the file still holds what the tool read ([asRead], for a tool that edits what it read)
     * and a notebook every chat carries in full stays within its size. Otherwise nothing is written
     * and [refused] gets why, with how much to clean up first.
     */
    suspend fun <T> checkedToolWrite(path: String, text: String, append: Boolean, asRead: AsRead?,
        refused: (String) -> T, write: suspend () -> T): T {
        val p = normalize(path)
        if (promptCap(p) == null) return write()
        return withContext(Dispatchers.IO) {
            mutex.withLock {
                val f = inside(File(root, p))
                // The tool built its text from the file as it read it; changed since, the text is stale.
                val read = asRead?.text
                val stale = asRead != null && (if (read == null) f.exists()
                    else !f.isFile || f.length() != read.toByteArray(Charsets.UTF_8).size.toLong() || f.readText() != read)
                if (stale) return@withLock refused(
                    "$p changed after this tool read it (a memory review may have saved it). Nothing was written: " +
                        "read it again and redo the change.")
                // A lessons book holding lessons is changed entry by entry: replacing it whole with
                // write_file would drop every lesson the new text leaves out.
                if (p == LESSONS && asRead == null && !append &&
                    !holdsNoLessons(readHead(f, LESSONS_HEAD_CHARS))) return@withLock refused(
                    "$p already holds lessons, so write_file does not replace it whole. Nothing was written: change, " +
                        "merge or remove entries with edit_file (one connected stretch of text per call, one call per " +
                        "place), or add a lesson at the end with edit_file: old is the last line or two as written, new is " +
                        "the same lines, a line break and \"- <lesson>\".")
                // Characters counted as they are read, so a big book is never held in memory whole.
                val before = if (f.isFile) f.reader(Charsets.UTF_8).use { reader ->
                    val buffer = CharArray(8192)
                    var count = 0L
                    while (true) { val n = reader.read(buffer); if (n < 0) break; count += n }
                    count
                } else 0L
                val after = if (append) before + text.length else text.length.toLong()
                val cap = checkNotNull(promptCap(p))
                // Compared as counted; the sizes in the message are only shortened for it.
                // How to clean up with the file tools; the background review has its own lesson tools.
                val how = if (p == LESSONS) " Clean it up with edit_file, a stretch at a time; it may shrink step by step."
                    else " When writing the whole file at once with write_file, write it at that size."
                val refusal = if (after <= cap || after <= before) null else promptCapRefusal(p,
                    before.coerceAtMost(Int.MAX_VALUE - 2L).toInt(), after.coerceAtMost(Int.MAX_VALUE - 1L).toInt(), how)
                if (refusal != null) refused(refusal) else write()
            }
        }
    }
    private fun rebuildIndex(dir: String) {
        val folder = File(root, dir)
        val files = folder.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".md") && it.name != INDEX && runCatching { inside(it) }.isSuccess }
            ?.sortedBy { it.name.lowercase() }.orEmpty()
        val index = File(folder, INDEX)
        if (files.isEmpty()) { index.delete(); return }
        val heading = if (dir.endsWith("people")) (if (english) "People" else "人物")
            else (if (english) "Circles & relationships" else "圈子与关系")
        val lines = files.map { f ->
            // Only the head: the title and first line are near the top, and a note can grow without limit.
            val text = readHead(f, INDEX_HEAD_CHARS)
            val summary = text.lineSequence().map { it.trim() }
                .firstOrNull { it.isNotEmpty() && !it.startsWith("#") }.orEmpty().take(100)
            "- [${titleOf(text, f.nameWithoutExtension)}](${f.name})" + if (summary.isNotEmpty()) " — $summary" else ""
        }
        atomic(index, "# $heading\n\n" + lines.joinToString("\n") + "\n")
    }

    private fun entry(p: String, f: File): Entry {
        val read = isText(p) && f.length() < 64_000 && runCatching { inside(f) }.isSuccess
        // Reads only up to the first heading, so a long file whose first line is its title costs one line.
        return Entry(p, f.length(), f.lastModified(),
            if (read) runCatching { f.useLines { titleOf(it, f.nameWithoutExtension) } }.getOrDefault(f.name) else f.name)
    }

    private fun atomic(target: File, text: String) {
        inside(target)
        target.parentFile?.mkdirs()
        val temporary = File.createTempFile(".orbit-", ".tmp", target.parentFile)
        try {
            temporary.writeText(text)
            Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            temporary.delete()
        }
    }

    fun template(p: String): String? = when (p) {
        LESSONS -> if (english) LESSONS_EN else LESSONS_ZH
        PROACTIVE -> if (english) "# Proactive preferences\n\nWhen, about what and how the user wants you to reach out first.\n\n" +
            "## Tell me about\n\n## Never tell me about\n\n## When\n\n## How\n"
            else "# 主动消息偏好\n\n用户希望你在什么时候、为了什么事、用什么方式主动找他。\n\n" +
            "## 想听的\n\n## 别跟我说\n\n## 什么时候\n\n## 怎么说\n"
        ALIGNMENT -> if (english) ALIGNMENT_EN else ALIGNMENT_ZH
        ALIGNMENT_STATE -> "schema_version: 1\nrelationship_contract: []\nuser_facets: {}\nworking_alliance: \"\"\n" +
            "observed_fit: \"\"\nproactivity_policies: []\nrepair_threads: []\n"
        PROGRESSION -> "outcomes: []\n"
        REPAIR -> "# Open frictions only: {id, trigger, opened, evidence: [message ids], clean_reviews}. No other text.\n[]\n"
        DEVICES -> if (english) "# Devices\n\n$DEVICES_NOTE_EN\n" else "# 设备\n\n$DEVICES_NOTE_ZH\n"
        else -> null
    }

    companion object {
        const val MAX_TEXT = 200_000
        /** Longest line the daily log takes; the rest is cut. */
        const val MAX_DAILY_LINE = 600
        const val MAX_FILE_BYTES = 50L * 1024 * 1024
        const val LESSONS = "LESSONS.md"
        const val PROACTIVE = "PROACTIVE_PREFERENCES.md"
        /**
         * Retired: the phone knows its time zone, the user's own goes in user.md and other people's in
         * their notes. An empty template is removed; one with something written moves to files/.
         */
        private const val OLD_TIMEZONES = "timezones.yaml"
        private val OLD_TIMEZONES_TEMPLATES = setOf(
            "# The user's time zone and those of people they deal with\nhome: \nothers: []\n",
            "# 用户所在的时区，以及常联系的人的时区\nhome: \nothers: []\n",
        ).map { spacesFolded(it) }.toSet()
        const val ALIGNMENT = "ALIGNMENT_SYNTHESIS.md"
        const val DEVICES = "DEVICES.md"
        private const val DEVICES_NOTE_EN = "The user's devices you can reach, such as a computer, NAS or server: name, " +
            "address, what it is for and how to connect. The background review keeps it, and every chat carries it. " +
            "Never write passwords or keys here."
        private const val DEVICES_NOTE_ZH = "用户那些你能连上的设备，比如电脑、NAS、服务器：名字、地址、用途和连接方式。" +
            "后台整理会维护它，每次聊天都会带上。不要写密码和密钥。"
        /** Lines of the device templates, old and new, that say nothing about a device; any other heading may name one. */
        private val DEVICES_FILLER = setOf(
            "# 设备", "# Devices",
            DEVICES_NOTE_EN, DEVICES_NOTE_ZH,
            "Devices you can reach (for example computers or a NAS on the user's Tailscale network): name, address, " +
                "what it is for and how to connect. Never write passwords here.",
            "你能连上的设备（比如用户 Tailscale 组网里的电脑、NAS）：名字、地址、用途和连接方式。不要写密码。",
        )
        /** Longest device list every chat carries. */
        const val MAX_DEVICES_PROMPT = 3000
        /** The alignment review's own state, beside the synthesis it writes (layout follows the exported review schema). */
        const val ALIGNMENT_STATE = "alignment/ALIGNMENT_STATE.yaml"
        const val PROGRESSION = "alignment/PROGRESSION_HISTORY.yaml"
        const val REPAIR = "alignment/REPAIR_THREADS.yaml"
        /** What the review in progress has written down page by page; begun anew with each review. */
        const val REVIEW_NOTES = "alignment/REVIEW_NOTES.md"
        val ALIGNMENT_DATA = listOf(ALIGNMENT_STATE, PROGRESSION, REPAIR, REVIEW_NOTES)
        /** Not one of the files Orbit reads or writes; the app keeps the user's Library pins here. */
        private const val PINS = "library_pins.json"
        val SINGLE = listOf(LESSONS, PROACTIVE, ALIGNMENT, DEVICES)
        private const val INDEX = "INDEX.md"
        /** Where older versions kept deleted files; removed on the next listing. */
        private const val OLD_TRASH = ".trash"
        /** Copies of files sent in the chat; see [snapshotForChat]. */
        private const val SENT = "sent"
        /** Orbit's place to work in: clones, drafts, in-between files. Not shown in the Library. */
        const val WORKSPACE = "workspace"
        /** Read-only copies of the unfinished tasks, kept by the app (see [OrbitTaskFiles]). */
        const val TASKS = "tasks"
        /** How much of a file in tasks/ is read to tell whether it is one of the app's copies. */
        private const val TASK_COPY_HEAD = 4_000
        /**
         * The only line of the data block (`---` … `---`) a task copy starts with, marking it as the
         * app's (see [OrbitTaskFiles]); formatted previews leave such a block out.
         */
        const val TASK_COPY_MARK = "orbit: task-copy"

        /** Whether [head], the start of a file in tasks/, is a task copy the app wrote. */
        fun isTaskCopy(head: String) = head.lineSequence().take(4).toList().let {
            it.size == 4 && it[0] == "---" && it[1] == TASK_COPY_MARK && it[2] == "---" && it[3].startsWith("# ")
        }

        /**
         * Runs [block] holding the lock the files of the Orbit folder [root] are changed under, so
         * deleting the folder and writing in it never overlap.
         */
        suspend fun <T> withFolderLock(root: File, block: () -> T): T =
            locks.computeIfAbsent(root.absolutePath) { Mutex() }.withLock { block() }
        private val SENT_FOLDER = Regex("\\d{8}-\\d{6}-[0-9a-f]{8}")
        /** The "yyyyMMdd-HHmmss" start of a sent folder's name. */
        private const val SECOND_PREFIX = 15
        private val SENT_PATH = Regex("$SENT/\\d{8}-\\d{6}-[0-9a-f]{8}/[^/]{1,120}")
        /** One file sent in the chat: 1 GB. */
        const val MAX_SEND_BYTES = 1L * 1024 * 1024 * 1024
        private val PEOPLE = Regex("memory/(people|groups)/[^/]{1,80}\\.md")
        private val DAILY = Regex("memory/\\d{4}-\\d{2}-\\d{2}\\.md")
        /** One alignment review a night: dreams/YYYY-MM-DD.md. */
        private val DREAM = Regex("dreams/\\d{4}-\\d{2}-\\d{2}\\.md")
        private val FILES = Regex("files/(?:[^/]{1,80}/){0,3}[^/]{1,120}")
        /** The built-in product docs: readable, never written through these tools (see OrbitDocs). */
        private val DOCS = Regex("docs/[^/]{1,80}\\.md")
        /** Readable here; written only by the memory tools. Keys are lower case. */
        private val CORE_READABLE = mapOf(
            "user.md" to "user.md",
            "memory.md" to "memory/memory.md",
            "memory/memory.md" to "memory/memory.md",
        )

        /** Why a path is refused, pointing at the tool that owns it when it is one of the core files. */
        private fun notOrbitFile(path: String, p: String): String = when (p.lowercase()) {
            "soul.md", "identity.md" ->
                "$path is already in your context in full. Use orbit_soul to read or change it."
            "user.md" ->
                "user.md is changed only with memory_review manage action=memory_change, target=user."
            "memory.md", "memory/memory.md" ->
                "memory.md is changed only with memory_review notes."
            else -> "Not one of Orbit's files: $path"
        }
        // Hooks are .sh or .py scripts the Orbit writes and edits as text.
        private val TEXT_EXTENSIONS = setOf("md", "txt", "yaml", "yml", "json", "csv", "html", "htm", "xml", "sh", "py")
        private val locks = ConcurrentHashMap<String, Mutex>()

        // Orbit ids whose templates were written in this app run.
        private val templated = ConcurrentHashMap.newKeySet<String>()

        /** [ensureTemplates] for an Orbit, once per app run; also removes stores older versions left behind. */
        suspend fun ensureTemplatesOnce(context: Context, orbitId: String) {
            if (orbitId in templated) return
            withContext(Dispatchers.IO) { runCatching { OrbitSecretFile.deleteRetired(context, orbitId) } }
            runCatching { of(context, orbitId).ensureTemplates() }.onSuccess { templated += orbitId }
        }

        /** Whether [p] is a person or circle note the app indexes. */
        fun isPeopleNote(p: String) = PEOPLE.matches(p) && !isIndex(p)

        fun of(context: Context, orbitId: String) =
            OrbitFiles(OrbitPreferences.getInstance(context).orbitDir(orbitId)) {
                LocaleUtils.usesEnglishPrompt(context.applicationContext)
            }

        /** At app start: every Orbit's trash from before deleting became permanent goes for good. */
        suspend fun dropOldTrash(context: Context) {
            val base = File(context.applicationContext.filesDir, "orbit")
            if (Files.isSymbolicLink(base.toPath())) return
            val realBase = runCatching { base.toPath().toRealPath() }.getOrNull() ?: return
            base.listFiles()
                // A linked folder could lead outside the app's Orbit folders; those are left alone.
                ?.filter { !Files.isSymbolicLink(it.toPath()) && it.isDirectory &&
                    runCatching { it.toPath().toRealPath().startsWith(realBase) }.getOrDefault(false) }
                ?.filter { Files.exists(File(it, OLD_TRASH).toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS) }
                ?.forEach { dir -> runCatching { OrbitFiles(dir).dropOldTrash() } }
        }

        fun normalize(path: String): String {
            val p = path.trim().replace('\\', '/').trimStart('/')
            val parts = p.split('/')
            // A cloned repository in workspace/ has dot files (.git, .env) Orbit may need to clear;
            // only "." and ".." stay refused there.
            val dotsAllowed = parts.firstOrNull() == WORKSPACE
            require(p.isNotEmpty() && p.none { it < ' ' } &&
                parts.none { it.isBlank() || if (dotsAllowed) it == "." || it == ".." else it.startsWith(".") }) { "Bad path: $path" }
            return p
        }

        fun allowed(p: String) = p in SINGLE || PEOPLE.matches(p) || DAILY.matches(p) || FILES.matches(p) ||
            p in ALIGNMENT_DATA || DREAM.matches(p)
        fun isIndex(p: String) = PEOPLE.matches(p) && p.endsWith("/$INDEX")
        /** Whether [p] is something inside workspace/ (not the folder itself). */
        fun isWorkspace(p: String) = p.startsWith("$WORKSPACE/") && p.length > WORKSPACE.length + 1

        /**
         * Deletes a whole Orbit folder. Unlike File.deleteRecursively, a link inside (a cloned repository
         * in workspace/ may have one) is removed itself, never what it points to. True when nothing is left.
         */
        fun deleteFolderWithoutLinks(dir: File): Boolean {
            val start = dir.toPath()
            if (!Files.exists(start, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return true
            return runCatching {
                if (Files.isSymbolicLink(start)) Files.delete(start)
                else Files.walkFileTree(start, object : java.nio.file.SimpleFileVisitor<java.nio.file.Path>() {
                    override fun visitFile(file: java.nio.file.Path, attrs: java.nio.file.attribute.BasicFileAttributes) =
                        java.nio.file.FileVisitResult.CONTINUE.also { runCatching { Files.delete(file) } }
                    override fun visitFileFailed(file: java.nio.file.Path, exc: java.io.IOException) =
                        java.nio.file.FileVisitResult.CONTINUE.also { runCatching { Files.delete(file) } }
                    override fun postVisitDirectory(d: java.nio.file.Path, e: java.io.IOException?) =
                        java.nio.file.FileVisitResult.CONTINUE.also { runCatching { Files.delete(d) } }
                })
            }.isSuccess && !Files.exists(start, java.nio.file.LinkOption.NOFOLLOW_LINKS)
        }
        fun isText(p: String) = p.substringAfterLast('.', "").lowercase() in TEXT_EXTENSIONS

        private const val ALIGNMENT_ZH = "# 对齐总结\n\n你和这位用户怎么相处。每晚的对齐复盘会重写它，每次聊天都会全文带上。\n\n" +
            "## 他是谁、该怎么帮他\n\n## 他从你这里得到什么\n\n## 红线\n\n## 当前的摩擦\n\n## 怎样让关系更好\n\n## 细节去哪找\n"
        private const val ALIGNMENT_EN = "# Alignment synthesis\n\nHow to be with this user. The nightly alignment review " +
            "rewrites it, and every chat carries it in full.\n\n## Who this user is and how to act for them\n\n## User value\n\n" +
            "## Boundaries\n\n## Current frictions\n\n## How you can strengthen the relationship\n\n## Where to look for detail\n"
        /** Lines of the alignment templates, old and new, that say nothing about the user. */
        private val ALIGNMENT_FILLER = setOf(
            "你和这位用户怎么相处。每晚的对齐复盘会重写它，每次聊天都会全文带上。",
            "How to be with this user. The nightly alignment review rewrites it, and every chat carries it in full.",
            "你对这位用户最重要的理解：他在乎什么、怎么判断好坏、喜欢怎么和你合作。后台自我整理会定期更新它。",
            "What matters most about this user: what they care about, how they judge good work, and how they like to " +
                "work with you. Background self-improvement keeps it current.",
        )
        /** Longest synthesis put into the prompt; the review keeps it far shorter. */
        const val MAX_ALIGNMENT_PROMPT = 8000
        /** Longest lessons book; every chat carries it in full, like the synthesis. */
        const val MAX_LESSONS_PROMPT = 8000
        /** How much of the lessons book [lessonsHead] reads: enough to cut a whole line and see there is more. */
        private const val LESSONS_HEAD_CHARS = MAX_LESSONS_PROMPT * 2
        private const val LESSONS_EN =
            "# Lessons\n\nConventions and lessons you picked up while working, for your future self.\n\n## Conventions\n\n## Lessons\n"
        private const val LESSONS_ZH = "# 经验本\n\n做事时攒下的约定和教训，写给以后的自己。\n\n## 约定\n\n## 教训\n"
        private fun spacesFolded(text: String) = text.replace(Regex("\\s+"), " ").trim()
        private val LESSONS_TEMPLATES = setOf(spacesFolded(LESSONS_EN), spacesFolded(LESSONS_ZH))

        /**
         * Whether a lessons book (its start, as [lessonsHead] reads it) is empty or still the app's
         * template in either language; any other text, a heading written as a lesson included, holds lessons.
         */
        internal fun holdsNoLessons(head: String): Boolean =
            head.length < LESSONS_HEAD_CHARS && (head.isBlank() || spacesFolded(head) in LESSONS_TEMPLATES)
        private const val INDEX_HEAD_CHARS = 4000

        /** The size a notebook every chat carries in full may reach, or null for any other file. */
        fun promptCap(p: String): Int? = when (p) {
            ALIGNMENT -> MAX_ALIGNMENT_PROMPT
            LESSONS -> MAX_LESSONS_PROMPT
            DEVICES -> MAX_DEVICES_PROMPT
            else -> null
        }

        /**
         * Why writing [after] over [before] would leave a notebook every chat carries bigger than the
         * prompt takes, or null when it may. A book already over its size may still shrink toward it.
         */
        fun promptCapRefusal(p: String, before: String?, after: String): String? =
            promptCapRefusal(p, before?.length ?: 0, after.length)

        /**
         * [promptCapRefusal] by length: [afterLength] may be Int.MAX_VALUE for a text too big to read.
         * [cleanupHow] says how the caller's tools clean the file up, added only when it asks for that.
         */
        fun promptCapRefusal(p: String, beforeLength: Int, afterLength: Int, cleanupHow: String = ""): String? {
            val cap = promptCap(p) ?: return null
            if (afterLength <= cap || afterLength <= beforeLength) return null
            val head = "$p would go over $cap characters, the most every chat carries in full. Nothing was written. "
            if (afterLength == Int.MAX_VALUE) return head + "Bring it down to $cap characters or fewer."
            // As memory.md: freeing just enough for one change means the next one fails again, so a
            // quarter of the book is cleaned up at once (or what the change needs, if more).
            val free = com.ai.assistance.operit.data.preferences.MemoryNotesRepository
                .charsToFree(beforeLength, afterLength, cap, cap / 4)
            return "$head(It would be $afterLength, now $beforeLength.) " +
                if (free >= beforeLength) "This change adds ${afterLength - beforeLength} characters, more than " +
                    "$p has room for: shorten the change itself by at least ${afterLength - cap} characters."
                else "Do not trim just enough for this one change: in one cleanup bring $p down to " +
                    "${beforeLength - free} characters or fewer (at least $free fewer), merging similar entries and " +
                    "dropping outdated or minor ones, then make the change.$cleanupHow"
        }

        private fun checkPromptCap(p: String, before: String?, after: String) {
            promptCapRefusal(p, before, after)?.let { throw IllegalArgumentException(it) }
        }

        /** The first [max] characters of [file], without reading the rest; empty when it is missing. */
        fun readHead(file: File, max: Int): String {
            if (!file.isFile) return ""
            return file.bufferedReader().use { reader ->
                val buffer = CharArray(max)
                var read = 0
                while (read < max) {
                    val n = reader.read(buffer, read, max - read)
                    if (n < 0) break
                    read += n
                }
                String(buffer, 0, read)
            }
        }

        /** The synthesis to put into every chat, or null while it is still an empty template. */
        fun alignmentForPrompt(text: String): String? {
            val said = text.lineSequence().map { it.trim() }
                .any { it.isNotEmpty() && !it.startsWith("#") && it !in ALIGNMENT_FILLER }
            return if (said) text.trim().take(MAX_ALIGNMENT_PROMPT) else null
        }

        /**
         * The device list to put into every chat (from [devicesHead]), or null while no device is
         * written. One written before the size limit can be longer; it is cut at a line.
         */
        fun devicesForPrompt(text: String, english: Boolean): String? {
            val said = text.lineSequence().map { it.trim() }
                .any { it.isNotEmpty() && it !in DEVICES_FILLER }
            if (!said) return null
            if (text.length <= MAX_DEVICES_PROMPT) return text.trim()
            var head = text.take(MAX_DEVICES_PROMPT)
            if (head.last().isHighSurrogate()) head = head.dropLast(1)
            // A line that ends right at the limit is whole; any other is cut back to the line before it.
            val wholeLine = text[head.length] == '\n' || text[head.length] == '\r'
            if (!wholeLine) head.lastIndexOfAny(charArrayOf('\n', '\r')).takeIf { it > 0 }?.let { head = head.substring(0, it) }
            val note = if (english) "(DEVICES.md is over $MAX_DEVICES_PROMPT characters; the rest is not shown here. " +
                "Read the file for all of it.)"
            else "（DEVICES.md 超过 $MAX_DEVICES_PROMPT 字，后面的没有放进来，要看全文就读这个文件。）"
            return head.trim() + "\n\n" + note
        }

        private val LESSONS_FILLER = setOf(
            "做事时攒下的约定和教训，写给以后的自己。",
            "Conventions and lessons you picked up while working, for your future self.",
        )

        /**
         * The lessons book to put into every chat, or null while it holds no lesson. A book written
         * before the size limit can be longer; it is cut at a line until the next review merges it.
         */
        fun lessonsForPrompt(text: String, english: Boolean): String? {
            // A text as long as [lessonsHead] reads may be only the start of a longer book.
            val more = text.length >= LESSONS_HEAD_CHARS
            val said = text.lineSequence().map { it.trim() }
                .any { it.isNotEmpty() && !it.startsWith("#") && it !in LESSONS_FILLER }
            if (!said && !more) return null
            // The limit counts the file as stored, as its writes do.
            val book = text
            if (book.length <= MAX_LESSONS_PROMPT && !more) return book.trim()
            // Cut after the last whole line; a first line longer than the limit is cut where it reaches it.
            var head = book.take(MAX_LESSONS_PROMPT)
            if (head.isNotEmpty() && head.last().isHighSurrogate()) head = head.dropLast(1)
            val wholeLine = book.length == head.length || book[head.length] == '\n' || book[head.length] == '\r'
            val cut = if (wholeLine) head
            else head.lastIndexOfAny(charArrayOf('\n', '\r')).let { if (it > 0) head.substring(0, it) else head }
            val note = if (english)
                "(LESSONS.md is over $MAX_LESSONS_PROMPT characters; the rest is not shown here. Read the file for all of it, " +
                    "and merge or drop entries to bring it under the limit.)"
            else "（LESSONS.md 超过 $MAX_LESSONS_PROMPT 字，后面的没有放进来。要看全文就读这个文件；合并重复、删掉过时的条目，把它压到上限以内。）"
            return listOf(cut.trim(), note).filter { it.isNotEmpty() }.joinToString("\n\n")
        }

        /** The Library's kind of a file, by extension. */

        fun kindOf(p: String): Kind = when (p.substringAfterLast('.', "").lowercase()) {
            "png", "jpg", "jpeg", "gif", "webp", "bmp", "heic" -> Kind.IMAGE
            "mp3", "wav", "m4a", "ogg", "aac", "flac", "opus" -> Kind.AUDIO
            "md", "txt", "pdf", "doc", "docx", "html", "htm", "csv", "json", "xls", "xlsx", "ppt", "pptx",
            "yaml", "yml", "xml", "rtf", "odt" -> Kind.DOCUMENT
            else -> Kind.OTHER
        }
        fun titleOf(text: String, fallback: String) = titleOf(text.lineSequence(), fallback)
        fun titleOf(lines: Sequence<String>, fallback: String) =
            lines.map { it.trim() }.firstOrNull { it.startsWith("#") && !it.startsWith("#!") }
                ?.trimStart('#')?.trim()?.takeIf { it.isNotEmpty() }?.take(80) ?: fallback
    }
}


/** What [OrbitFiles.syncTaskCopies] left at one task copy: its text's digest and the file as it was then. */
data class TaskCopyStamp(val digest: String, val size: Long, val modifiedNanos: Long, val key: String?)

/** The text is in place, but the file could not be pinned down, so it is checked in full next time. */
private val NOT_STAMPED = TaskCopyStamp("", -1, -1, null)

internal fun taskCopyDigest(text: String): String = java.util.Base64.getEncoder().encodeToString(
    java.security.MessageDigest.getInstance("SHA-256").digest(text.toByteArray()))
