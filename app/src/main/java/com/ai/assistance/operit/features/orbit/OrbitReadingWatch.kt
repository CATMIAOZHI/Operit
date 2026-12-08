package com.ai.assistance.operit.features.orbit

import android.content.Context
import com.ai.assistance.operit.R
import com.ai.assistance.operit.data.dao.OrbitTaskDao
import com.ai.assistance.operit.data.model.OrbitReadingWatchRow
import com.ai.assistance.operit.data.model.OrbitTaskEntity
import com.ai.assistance.operit.data.preferences.OrbitPreferences
import com.ai.assistance.operit.features.reading.ReaderProviderException
import com.ai.assistance.operit.features.reading.ReadingState
import com.ai.assistance.operit.util.AppLogger
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The WATCH source `reading` (or `reading:<n>`): keeps comments ready [n][DEFAULT_AHEAD] chapters
 * past the one the user has open in Legado (commented, skipped or a volume heading count as ready).
 * `reading@<book_id>` (or `reading:<n>@<book_id>`) keeps one book ready from where the user is in it,
 * whichever book is open, so someone reading several books has a watch for each.
 * Writing takes time, so Orbit works in batches: it is woken once fewer than half of them are ready
 * and fills them all up again. The app checks this itself, so a check that finds enough costs no
 * tokens. Legado tells Operit when the user turns a page; then a reading watch that would wake runs
 * now instead of at its next time.
 *
 * One watch keeps a book ready: of the watches on the same book (or on the open book), the oldest
 * on works and the rest stay quiet, and a watch on the open book leaves alone a book with its own.
 * Otherwise one page turn would wake Orbit once per watch to write the same chapters.
 */
internal object OrbitReadingWatch {
    const val SOURCE = "reading"
    const val DEFAULT_AHEAD = 20
    val AHEAD_RANGE = 2..50
    /** Page turns come every few seconds; one check after the first of a burst sees where the user ends up. */
    private const val PROGRESS_DELAY_MS = 30_000L

    data class Check(val wake: Boolean, val observation: String)

    /** What a reading watch follows; [book] null is the book open in Legado. */
    data class Target(val ahead: Int, val book: String?)

    fun isReading(source: String) = source == SOURCE || source.startsWith("$SOURCE:") || source.startsWith("$SOURCE@")

    /** Reads `reading`, `reading:<n>`, `reading@<book_id>` or `reading:<n>@<book_id>`; book ids are URLs, so they go last. */
    fun parse(source: String): Target {
        require(isReading(source)) { "Not a reading watch" }
        val rest = source.removePrefix(SOURCE)
        val book = if ('@' in rest) rest.substringAfter('@').trim() else null
        require(book == null || book.isNotEmpty()) { "reading@<book_id> takes the book_id from orbit_reading where or books" }
        // The name of the field, not its value: copied from the docs instead of from where or books.
        require(book == null || (!book.equals("book_id", ignoreCase = true) && '<' !in book && '>' !in book)) {
            "Put the real book_id after reading@, copied whole from orbit_reading where (book.book_id) or books (books[].book_id)"
        }
        val chapters = rest.substringBefore('@').removePrefix(":").trim()
        require(chapters.isEmpty() || chapters.toIntOrNull() in AHEAD_RANGE) { "reading:<chapters> takes 2 to 50 (default 20)" }
        return Target(chapters.toIntOrNull() ?: DEFAULT_AHEAD, book)
    }

    /** How many chapters past the open one the watch keeps ready. */
    fun ahead(source: String): Int = runCatching { parse(source).ahead }.getOrDefault(DEFAULT_AHEAD)

    /** The book a watch follows, or "" for the open book; null for a source that is not a reading watch. */
    private fun key(source: String): String? = runCatching { parse(source).book.orEmpty() }.getOrNull()

    /** Whether [old] and [new] follow the same book (only how far ahead may differ). */
    fun sameBook(old: String, new: String) = key(old) != null && key(old) == key(new)

    /**
     * Refuses a second watch on the same book (or a second on the open book): it would wake Orbit
     * again for the same chapters. [except] is the task being made or changed.
     */
    suspend fun requireOnlyWatch(dao: OrbitTaskDao, orbitId: String, source: String, except: String) {
        val key = key(source) ?: return
        val other = dao.readingWatches(orbitId).firstOrNull { it.id != except && key(it.source) == key } ?: return
        val paused = if (other.state == "PAUSED") " It is paused; resume it with action=resume and task_id ${other.id}." else ""
        error((if (key.isEmpty()) "Reading watch task_id ${other.id} already follows the book open in Legado."
            else "Reading watch task_id ${other.id} already keeps this book ready.") +
            " Change that one with action=update and task_id ${other.id} instead of making another.$paused")
    }

    /**
     * A book id that Legado does not have is refused when the watch is made, not at its first check.
     * When Legado cannot be asked (not running), the watch is kept and its checks tell.
     */
    suspend fun requireOnShelf(context: Context, orbitId: String, source: String) {
        val book = runCatching { parse(source).book }.getOrNull() ?: return
        val shelf = try {
            OrbitReading(context, orbitId).books()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return
        }
        require(shelf.any { it.id == book }) {
            "No book with book_id $book on the Legado bookshelf. Copy book_id whole from orbit_reading where " +
                "(book.book_id) or books (books[].book_id); chapters ahead go before the @, as reading:30@<book_id>"
        }
    }

    /** Begins what a check says when another watch keeps the book ready (see [leftToAnother]). */
    private const val LEFT_TO_ANOTHER = "Another reading watch keeps this book ready"

    /** The check left the book to another watch, so this one had nothing to do. */
    fun leftToAnother(observation: String) = observation.startsWith(LEFT_TO_ANOTHER)

    /**
     * Checks on its own: on, not waiting on another task (EVENT), and its goal, if any, on too. Only
     * such a watch can keep a book ready, so only such a watch takes a book from another.
     */
    private fun runs(row: OrbitReadingWatchRow) = row.state == "ACTIVE" && row.scheduleMode != "EVENT" &&
        (row.goalId.isEmpty() || row.goalState == "ACTIVE")

    /**
     * Reads Legado and the saved comments; no model. A Legado that is not running is not being read:
     * that is a quiet skip, and its next page turn brings a check (see [onProgress]). Other failures
     * are told to the user in their words.
     */
    suspend fun check(context: Context, task: OrbitTaskEntity): Check {
        val target = parse(task.source)
        val running = OrbitTaskRepository(context).dao.readingWatches(task.orbitId).filter(::runs)
        val mine = target.book.orEmpty()
        // [running] has no watch waiting on another task (no longer allowed), so such an old one
        // yields here to a watch on its book, and below to one following the open book.
        val first = running.firstOrNull { key(it.source) == mine }
        if (first != null && first.id != task.id) return Check(false,
            "$LEFT_TO_ANOTHER (task_id ${first.id}), so this one stays quiet.")
        val own = if (target.book == null) running.mapNotNull { key(it.source)?.takeIf(String::isNotEmpty) }.toSet()
            else emptySet()
        val follower = running.firstOrNull { key(it.source) == "" }
            ?.takeIf { task.scheduleMode == "EVENT" && target.book != null }
        val reading = OrbitReading(context, task.orbitId)
        return explained(context) {
            // That book is open, so the watch following the open book keeps it ready.
            if (follower != null && reading.readingState(null).book.id == target.book) {
                Check(false, "$LEFT_TO_ANOTHER (task_id ${follower.id}), so this one stays quiet.")
            } else look(reading, target, own, reading.readingState(target.book))
        }
    }

    /** Legado's failures as a check: not reading is a quiet skip, the rest are told to the user. */
    private suspend fun explained(context: Context, block: suspend () -> Check): Check = try {
        block()
    } catch (e: ReaderProviderException) {
        when (e.reason) {
            ReaderProviderException.Reason.NO_RECENT_BOOK, ReaderProviderException.Reason.EMPTY_BOOKSHELF ->
                Check(false, "No book is open in Legado yet.")
            // The system stopped Legado in the background; the user is not reading right now.
            ReaderProviderException.Reason.CONNECTION_FAILED ->
                Check(false, "Legado is not running, so the user is not reading now.")
            ReaderProviderException.Reason.LEGADO_NOT_INSTALLED ->
                throw IllegalStateException(context.getString(R.string.orbit_watch_reading_not_installed), e)
            else -> throw IllegalStateException(context.getString(R.string.orbit_watch_reading_failed, e.message.orEmpty()), e)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        // Such as a reply from Legado missing a field: still told to the user in their words.
        throw IllegalStateException(context.getString(R.string.orbit_watch_reading_failed, e.message.orEmpty()), e)
    }

    /** How far [state]'s book is ready; [own] are books with their own watch, which this one leaves alone. */
    private suspend fun look(reading: OrbitReading, target: Target, own: Set<String>, state: ReadingState): Check {
        val ahead = target.ahead
        val book = state.book
        if (book.id in own) return Check(false, "$LEFT_TO_ANOTHER: \"${book.name}\" has its own watch.")
        // A kept list from before the book grew would pull a new chapter back onto an old one.
        val catalog = reading.catalog(book.id).let {
            if (state.chapterIndex >= it.size || book.totalChapterCount > it.size) reading.catalog(book.id, fresh = true) else it
        }
        if (catalog.isEmpty()) return Check(false, "\"${book.name}\" has no chapters in Legado.")
        val index = state.chapterIndex.coerceIn(0, catalog.size - 1)
        val ready = reading.readyIndexes(book.id, catalog)
        // Ready in a row from the open chapter; near the end of the book, what is left is enough.
        var inRow = 0
        while (index + inRow < catalog.size && index + inRow in ready) inRow++
        val left = catalog.size - index
        // Woken when fewer than half (rounded up) of the chapters after the open one are ready.
        val half = (ahead + 1) / 2
        val enough = minOf(left, half + 1)
        if (inRow >= enough) return Check(false,
            "\"${book.name}\": chapters ${index + 1} to ${index + inRow} are ready; " +
                "Orbit is woken once fewer than $half after the open chapter are.")
        val missing = index + inRow
        val last = index + minOf(left, ahead + 1) - 1
        val title = state.chapterTitle?.takeIf { it.isNotBlank() } ?: catalog[index].title
        val where = if (target.book == null) "The user is reading \"${book.name}\" in Legado (book_id: ${book.id}), "
            else "This watch follows \"${book.name}\" in Legado (book_id: ${book.id}); the user is at "
        return Check(true, where +
            "chapter ${index + 1} \"$title\" of ${catalog.size}. This watch keeps comments ready $ahead chapters past " +
            "the user's chapter (with your comments, skipped, or a volume heading) and wakes you when fewer than $half are. " +
            "Chapter ${missing + 1} \"${catalog[missing].title}\" is the first not ready: go on from there with orbit_reading, " +
            "as docs/reading.md says, until every chapter up to ${last + 1} is ready. Give book_id ${book.id} to every " +
            "orbit_reading call: the user may open another book meanwhile.")
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pending = AtomicBoolean(false)

    /** Called when Legado says the user turned a page; cheap, and does nothing while no reading watch is on. */
    fun onProgress(context: Context) {
        val app = context.applicationContext
        if (!pending.compareAndSet(false, true)) return
        scope.launch {
            try {
                delay(PROGRESS_DELAY_MS)
            } finally {
                // Page turns from here on start the next check.
                pending.set(false)
            }
            try {
                bringForward(app)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.w("OrbitReadingWatch", "Reading check failed: ${e.message}")
            }
        }
    }

    /**
     * The watch keeping the open book ready runs now if it would wake Orbit for something new: the
     * book's own watch, else the one following the open book. One that is due, running, or would only
     * say what it said last time is left alone. Legado is asked once, and only when a watch could move.
     */
    private suspend fun bringForward(context: Context) {
        val orbit = OrbitPreferences.getInstance(context).current().active?.takeIf { !it.deleting } ?: return
        val repo = OrbitTaskRepository(context)
        val running = repo.dao.readingWatches(orbit.id).filter(::runs)
        if (running.isEmpty()) return
        val reading = OrbitReading(context, orbit.id)
        val state = try {
            reading.readingState(null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return
        }
        // Only the open book moved; a watch on another book has nothing new to see.
        val owner = running.firstOrNull { key(it.source) == state.book.id }
            ?: running.firstOrNull { key(it.source) == "" } ?: return
        // Changed since it was picked (such as bound to another book): this look is not about it.
        val task = repo.dao.task(owner.id)?.takeIf { it.version == owner.version && it.state == "ACTIVE" } ?: return
        val now = System.currentTimeMillis()
        if (task.nextRunAt <= now || repo.dao.pendingEvent(task.id, task.version) != null) return
        val target = runCatching { parse(task.source) }.getOrNull() ?: return
        val check = try {
            look(reading, target, emptySet(), state)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return
        }
        if (!check.wake || OrbitTaskRunner.sha(check.observation) == task.lastFingerprint) return
        if (repo.dao.bringForward(task.id, task.version, now) > 0) OrbitTaskScheduler.reschedule(context)
    }
}
